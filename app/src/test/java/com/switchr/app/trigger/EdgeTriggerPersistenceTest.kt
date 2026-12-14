@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package com.switchr.app.trigger

import androidx.datastore.preferences.core.emptyPreferences
import com.switchr.app.mru.CatalogSnapshot
import com.switchr.app.mru.HomePackageResolver
import com.switchr.app.mru.ImePackageResolver
import com.switchr.app.mru.LaunchableAppCatalog
import com.switchr.app.mru.LaunchableAppInfo
import com.switchr.app.mru.MruEngine
import com.switchr.app.mru.MruEntry
import com.switchr.app.mru.MruPersistedState
import com.switchr.app.mru.MruPersistenceStore
import com.switchr.app.mru.TriggerMruSyncCoordinator
import com.switchr.app.mru.UsageResumeEvent
import com.switchr.app.mru.UsageStatsGateway
import com.switchr.app.mru.UsageStatsPermissionState
import java.io.File
import java.io.IOException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class EdgeTriggerPersistenceTest {

    @Rule
    @JvmField
    val tempFolder = TemporaryFolder()

    private class FakeEdgeTriggerPersistence(
        initialState: EdgeTriggerPersistedState = EdgeTriggerPersistedState(),
    ) : EdgeTriggerConfigPersistenceStore {
        var state: EdgeTriggerPersistedState = initialState
        var readDelayMs: Long = 0L
        var readError: Exception? = null
        var writeError: Exception? = null
        var readCount: Int = 0
            private set
        var writeCount: Int = 0
            private set

        override suspend fun readState(): EdgeTriggerPersistedState {
            readCount++
            if (readDelayMs > 0L) delay(readDelayMs)
            readError?.let { throw it }
            return state
        }

        override suspend fun writeState(state: EdgeTriggerPersistedState) {
            writeCount++
            writeError?.let { throw it }
            this.state = state
        }
    }

    private class FakeMruStore(
        var state: MruPersistedState = MruPersistedState(),
    ) : MruPersistenceStore {
        var writeStateCount: Int = 0
            private set
        var writeMruCount: Int = 0
            private set

        override suspend fun readState(): MruPersistedState = state

        override suspend fun writeState(state: MruPersistedState) {
            writeStateCount++
            this.state = state
        }

        override suspend fun writeMruEntries(entries: List<MruEntry>) {
            writeMruCount++
            this.state = this.state.copy(mruEntries = entries)
        }
    }

    @Test
    fun codecRoundTripAndCorruptPreferencesDefensiveFallback() {
        val custom = EdgeTriggerPersistedState(
            leftEdgeRole = EdgeRole.SLIDEBAR,
            rightEdgeRole = EdgeRole.DISABLED,
            portraitProfile = OrientationTriggerProfile(
                enabled = false,
                topOffsetFraction = 0.45f,
                standardHeightDp = 152,
                extendedHeightFraction = 0.75f,
                thicknessDp = 36,
            ),
            landscapeProfile = OrientationTriggerProfile(
                enabled = true,
                topOffsetFraction = 0.12f,
                standardHeightDp = 96,
                extendedHeightFraction = 0.50f,
                thicknessDp = 16,
            ),
            imeBehavior = ImeBehavior.HIDE,
            imeBackGapDp = 140,
            autoHideInFullscreen = false,
            autoPauseInLandscape = true,
            coexistenceMode = BackCoexistenceMode.EXTENDED_ABOVE_200DP,
            extendedBackDelegationMode = ExtendedBackDelegationMode.LEFT_ONLY,
            requestSystemGestureExclusion = false,
            diagnosticOverlayVisible = true,
            onboardingCompleted = true,
        )

        val mutable = emptyPreferences().toMutablePreferences()
        EdgeTriggerPreferencesCodec.writeState(mutable, custom)
        val roundTripped = EdgeTriggerPreferencesCodec.decodeState(mutable)
        assertEquals(custom, roundTripped)

        // Corrupt values: NaN, Infinity, wildly out-of-range Ints, unknown enum tokens
        val corrupt = emptyPreferences().toMutablePreferences().apply {
            this[EdgeTriggerPreferencesCodec.KEY_LEFT_EDGE_ROLE] = "UNKNOWN_ROLE"
            this[EdgeTriggerPreferencesCodec.KEY_RIGHT_EDGE_ROLE] = "BOGUS"
            this[EdgeTriggerPreferencesCodec.KEY_PORTRAIT_TOP_OFFSET] = Float.NaN
            this[EdgeTriggerPreferencesCodec.KEY_PORTRAIT_STD_HEIGHT_DP] = 999
            this[EdgeTriggerPreferencesCodec.KEY_PORTRAIT_EXT_HEIGHT_FRAC] = Float.POSITIVE_INFINITY
            this[EdgeTriggerPreferencesCodec.KEY_PORTRAIT_THICKNESS_DP] = -10
            this[EdgeTriggerPreferencesCodec.KEY_LANDSCAPE_TOP_OFFSET] = 5.0f
            this[EdgeTriggerPreferencesCodec.KEY_LANDSCAPE_STD_HEIGHT_DP] = 4
            this[EdgeTriggerPreferencesCodec.KEY_LANDSCAPE_EXT_HEIGHT_FRAC] = -0.5f
            this[EdgeTriggerPreferencesCodec.KEY_LANDSCAPE_THICKNESS_DP] = 500
            this[EdgeTriggerPreferencesCodec.KEY_IME_BEHAVIOR] = "NOT_AN_IME_MODE"
            this[EdgeTriggerPreferencesCodec.KEY_IME_BACK_GAP_DP] = -20
            this[EdgeTriggerPreferencesCodec.KEY_COEXISTENCE_MODE] = "INVALID_MODE"
            this[EdgeTriggerPreferencesCodec.KEY_EXTENDED_BACK_DELEGATION] = "INVALID_DELEGATION"
        }

        val recovered = EdgeTriggerPreferencesCodec.decodeState(corrupt)
        assertEquals(EdgeRole.SLIDE, recovered.leftEdgeRole)
        assertEquals(EdgeRole.SLIDE, recovered.rightEdgeRole)
        assertEquals(
            OrientationTriggerProfile.DEFAULT_PORTRAIT_TOP_OFFSET_FRACTION,
            recovered.portraitProfile.topOffsetFraction,
            0.0001f,
        )
        assertEquals(OrientationTriggerProfile.MAX_STANDARD_HEIGHT_DP, recovered.portraitProfile.standardHeightDp)
        assertEquals(
            OrientationTriggerProfile.TWO_THIRDS_FRACTION,
            recovered.portraitProfile.extendedHeightFraction,
            0.0001f,
        )
        assertEquals(OrientationTriggerProfile.MIN_THICKNESS_DP, recovered.portraitProfile.thicknessDp)
        assertEquals(
            OrientationTriggerProfile.MAX_TOP_OFFSET_FRACTION,
            recovered.landscapeProfile.topOffsetFraction,
            0.0001f,
        )
        assertEquals(OrientationTriggerProfile.MIN_STANDARD_HEIGHT_DP, recovered.landscapeProfile.standardHeightDp)
        assertEquals(
            OrientationTriggerProfile.MIN_EXTENDED_HEIGHT_FRACTION,
            recovered.landscapeProfile.extendedHeightFraction,
            0.0001f,
        )
        assertEquals(OrientationTriggerProfile.MAX_THICKNESS_DP, recovered.landscapeProfile.thicknessDp)
        assertEquals(ImeBehavior.TRIM_ABOVE_IME, recovered.imeBehavior)
        assertEquals(0, recovered.imeBackGapDp)
        assertEquals(BackCoexistenceMode.STANDARD_200DP_CAP, recovered.coexistenceMode)
        assertEquals(ExtendedBackDelegationMode.BOTH_EDGES, recovered.extendedBackDelegationMode)
    }

    @Test
    fun realFileDataStorePersistsAndRecoversCorruptProtobuf() = runTest {
        val storeFile = File(tempFolder.root, "nested/switchr_edge_triggers.preferences_pb")
        val target = EdgeTriggerPersistedState(
            leftEdgeRole = EdgeRole.SLIDE,
            rightEdgeRole = EdgeRole.SLIDEBAR,
            portraitProfile = OrientationTriggerProfile(
                enabled = true,
                topOffsetFraction = 0.30f,
                standardHeightDp = 160,
                extendedHeightFraction = 0.5f,
                thicknessDp = 28,
            ),
            imeBackGapDp = 88,
            coexistenceMode = BackCoexistenceMode.EXTENDED_ABOVE_200DP,
            onboardingCompleted = true,
        )

        val job1 = SupervisorJob()
        val scope1 = CoroutineScope(job1 + Dispatchers.IO)
        val ds1 = createFileBackedEdgeTriggerDataStore(storeFile, scope1)
        val repo1 = EdgeTriggerConfigRepository(
            persistence = DataStoreEdgeTriggerPersistence(ds1),
            ioDispatcher = Dispatchers.IO,
        )
        repo1.hydrate()
        val mutRes = repo1.updateTriggerSettings { target }
        assertTrue(mutRes is EdgeTriggerMutationResult.Committed)
        job1.cancelAndJoin()
        assertTrue(storeFile.isFile && storeFile.length() > 0L)

        // Reload in fresh DataStore instance
        val job2 = SupervisorJob()
        val scope2 = CoroutineScope(job2 + Dispatchers.IO)
        val ds2 = createFileBackedEdgeTriggerDataStore(storeFile, scope2)
        val repo2 = EdgeTriggerConfigRepository(
            persistence = DataStoreEdgeTriggerPersistence(ds2),
            ioDispatcher = Dispatchers.IO,
        )
        val reloaded = repo2.hydrate()
        assertEquals(target, reloaded)
        job2.cancelAndJoin()

        // Corrupt bytes recover cleanly without crash
        storeFile.writeBytes(byteArrayOf(0x00, 0xFF.toByte(), 0x42, 0x13))
        val job3 = SupervisorJob()
        val scope3 = CoroutineScope(job3 + Dispatchers.IO)
        val ds3 = createFileBackedEdgeTriggerDataStore(storeFile, scope3)
        val repo3 = EdgeTriggerConfigRepository(
            persistence = DataStoreEdgeTriggerPersistence(ds3),
            ioDispatcher = Dispatchers.IO,
        )
        val recovered = repo3.hydrate()
        assertEquals(EdgeTriggerPersistedState(), recovered)
        job3.cancelAndJoin()
    }

    @Test
    fun writeFailureRollsBackAtomicallyAndReadFailureBlocksBlindOverwriteUntilRecovered() = runTest {
        val hub = EdgeTriggerRuntimeHub()
        val initialDisk = EdgeTriggerPersistedState(
            leftEdgeRole = EdgeRole.SLIDEBAR,
            imeBackGapDp = 120,
            onboardingCompleted = false,
        )

        // Counterexample 1: initial read error enters degraded state and rejects blind writes
        val failingReadStore = FakeEdgeTriggerPersistence(initialDisk).apply {
            readError = IOException("disk_unreadable")
        }
        val failingRepo = EdgeTriggerConfigRepository(
            persistence = failingReadStore,
            ioDispatcher = Dispatchers.Unconfined,
            currentHubConfigProvider = { hub.configFlow.value },
            onStatePublished = { hub.applyTriggerSettings(it) },
            onPersistenceSnapshotPublished = { hub.publishPersistenceSnapshot(it) },
        )
        val blockedResult = failingRepo.setOnboardingCompleted(true)
        assertTrue(blockedResult is EdgeTriggerMutationResult.PersistenceFailed)
        assertEquals(0, failingReadStore.writeCount)
        assertEquals(initialDisk, failingReadStore.state)
        assertFalse(hub.persistenceFlow.value.isHydrated)
        assertTrue(hub.persistenceFlow.value.isPersistenceDegraded)

        // Read error clears -> next call hydrates properly instead of overwriting disk with defaults
        failingReadStore.readError = null
        val recoveredResult = failingRepo.setOnboardingCompleted(true)
        assertTrue(recoveredResult is EdgeTriggerMutationResult.Committed)
        assertEquals(initialDisk.copy(onboardingCompleted = true), failingReadStore.state)
        assertTrue(hub.persistenceFlow.value.isHydrated)
        assertFalse(hub.persistenceFlow.value.isPersistenceDegraded)
        assertTrue(hub.persistenceFlow.value.onboardingCompleted)
        assertEquals(EdgeRole.SLIDEBAR, hub.configFlow.value.leftEdge.role)

        // Counterexample 2: write failure during mutation preserves committedState, disk, and hub
        failingReadStore.writeError = IOException("disk_full")
        val failedUpdate = failingRepo.updateTriggerSettings {
            it.copy(rightEdgeRole = EdgeRole.DISABLED, imeBackGapDp = 40)
        }
        assertTrue(failedUpdate is EdgeTriggerMutationResult.PersistenceFailed)
        assertEquals(EdgeRole.SLIDE, failingRepo.state.value.rightEdgeRole)
        assertEquals(120, failingRepo.state.value.imeBackGapDp)
        assertEquals(EdgeRole.SLIDE, hub.configFlow.value.rightEdge.role)
        assertEquals(120, hub.configFlow.value.imeBackGapDp)
        assertEquals(EdgeRole.SLIDE, failingReadStore.state.rightEdgeRole)

        // Validation failure does not persist either
        failingReadStore.writeError = null
        val rejected = failingRepo.updateTriggerSettings {
            it.copy(imeBackGapDp = 999)
        }
        assertTrue(rejected is EdgeTriggerMutationResult.ValidationRejected)
        assertEquals(120, failingRepo.state.value.imeBackGapDp)
    }

    @Test
    fun resetTriggerSettingsRestoresDefaultsWhilePreservingOnboardingCompleted() = runTest {
        val hub = EdgeTriggerRuntimeHub()
        val store = FakeEdgeTriggerPersistence(
            EdgeTriggerPersistedState(
                leftEdgeRole = EdgeRole.DISABLED,
                coexistenceMode = BackCoexistenceMode.EXTENDED_ABOVE_200DP,
                imeBackGapDp = 40,
                onboardingCompleted = true,
            ),
        )
        val repo = EdgeTriggerConfigRepository(
            persistence = store,
            ioDispatcher = Dispatchers.Unconfined,
            currentHubConfigProvider = { hub.configFlow.value },
            onStatePublished = { hub.applyTriggerSettings(it) },
            onPersistenceSnapshotPublished = { hub.publishPersistenceSnapshot(it) },
        )
        repo.hydrate()
        val resetRes = repo.resetTriggerSettings()
        assertTrue(resetRes is EdgeTriggerMutationResult.Committed)
        val expected = EdgeTriggerPersistedState(onboardingCompleted = true)
        assertEquals(expected, repo.state.value)
        assertEquals(expected, store.state)
        assertTrue(hub.persistenceFlow.value.onboardingCompleted)
        assertEquals(EdgeRole.SLIDE, hub.configFlow.value.leftEdge.role)
        assertEquals(BackCoexistenceMode.STANDARD_200DP_CAP, hub.configFlow.value.coexistenceMode)
    }

    @Test
    fun coldStartInterleavingConvergesDisjointMruAndTriggerFieldsWithZeroSpuriousWrites() = runTest {
        val mruStore = FakeMruStore(
            MruPersistedState(
                pinnedSetBinding = PinnedSetBinding.PER_EDGE,
                edgeExclusions = mapOf("com.google.android.gm" to EdgeExclusionMode.RIGHT_ONLY),
            ),
        )
        val triggerStore = FakeEdgeTriggerPersistence(
            EdgeTriggerPersistedState(
                leftEdgeRole = EdgeRole.SLIDE,
                rightEdgeRole = EdgeRole.SLIDEBAR,
                coexistenceMode = BackCoexistenceMode.EXTENDED_ABOVE_200DP,
                imeBackGapDp = 160,
                onboardingCompleted = true,
            ),
        ).apply {
            // Delay triggerStore read so MRU hydrates and seeds hub first
            readDelayMs = 40L
        }

        val hub = EdgeTriggerRuntimeHub()
        val testDispatcher = StandardTestDispatcher(testScheduler)
        val coordinatorSupervisor = SupervisorJob(coroutineContext[Job])
        val coordinatorScope = CoroutineScope(testDispatcher + coordinatorSupervisor)

        val catalog = object : LaunchableAppCatalog {
            override fun queryLaunchableApps(): CatalogSnapshot = CatalogSnapshot(
                appsByPackage = mapOf(
                    "com.google.android.gm" to LaunchableAppInfo(
                        packageName = "com.google.android.gm",
                        activityName = "com.google.android.gm.MainActivity",
                        label = "Gmail",
                    ),
                ),
                isAuthoritative = true,
            )
        }
        val mruEngine = MruEngine(
            catalog = catalog,
            imeResolver = object : ImePackageResolver {
                override fun queryImePackages(): Set<String> = emptySet()
            },
            homeResolver = object : HomePackageResolver {
                override fun queryHomePackages(): Set<String> = emptySet()
            },
            usageStatsGateway = object : UsageStatsGateway {
                override fun checkPermission() = UsageStatsPermissionState.DENIED
                override fun queryResumeEvents(beginEpochMs: Long, endEpochMs: Long) = emptyList<UsageResumeEvent>()
            },
            persistence = mruStore,
            engineScope = coordinatorScope,
        )
        val triggerRepo = EdgeTriggerConfigRepository(
            persistence = triggerStore,
            ioDispatcher = testDispatcher,
            currentHubConfigProvider = { hub.configFlow.value },
            onStatePublished = { hub.applyTriggerSettings(it) },
            onPersistenceSnapshotPublished = { hub.publishPersistenceSnapshot(it) },
        )

        try {
            val syncJob = TriggerMruSyncCoordinator.start(
                scope = coordinatorScope,
                mruEngine = mruEngine,
                triggerHub = hub,
            )
            // Also mimic SwitchrMruStoreProvider.syncMruOwnedFields followed by delayed triggerRepo.hydrate()
            advanceUntilIdle()
            hub.syncMruOwnedFields(
                appExclusions = mruEngine.state.value.edgeExclusions,
                pinnedSetBinding = mruEngine.state.value.pinnedSetBinding,
            )

            triggerRepo.hydrate()
            advanceUntilIdle()

            val converged = hub.configFlow.value
            // Trigger-owned fields survived MRU seeding
            assertEquals(EdgeRole.SLIDEBAR, converged.rightEdge.role)
            assertEquals(BackCoexistenceMode.EXTENDED_ABOVE_200DP, converged.coexistenceMode)
            assertEquals(160, converged.imeBackGapDp)
            assertTrue(hub.persistenceFlow.value.onboardingCompleted)

            // MRU-owned fields survived delayed triggerRepo hydration
            assertEquals(PinnedSetBinding.PER_EDGE, converged.leftEdge.pinnedSetBinding)
            assertEquals(PinnedSetBinding.PER_EDGE, converged.rightEdge.pinnedSetBinding)
            assertEquals(mapOf("com.google.android.gm" to EdgeExclusionMode.RIGHT_ONLY), converged.appExclusions)

            // Zero spurious writes back to either DataStore
            assertEquals(0, mruStore.writeStateCount)
            assertEquals(0, triggerStore.writeCount)

            syncJob.cancel()
        } finally {
            mruEngine.close()
            coordinatorSupervisor.cancelAndJoin()
        }
    }
}
