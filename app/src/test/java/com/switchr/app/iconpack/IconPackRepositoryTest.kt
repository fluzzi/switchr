@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package com.switchr.app.iconpack

import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.mutablePreferencesOf
import com.switchr.app.model.AppProfileKey
import com.switchr.app.mru.CatalogSnapshot
import com.switchr.app.mru.ImePackageResolver
import com.switchr.app.mru.LaunchableAppCatalog
import com.switchr.app.mru.LaunchableAppInfo
import com.switchr.app.mru.MruEngine
import com.switchr.app.mru.MruEntry
import com.switchr.app.mru.MruPersistedState
import com.switchr.app.mru.MruPersistenceStore
import com.switchr.app.mru.PinnedAppsConfig
import com.switchr.app.mru.PinnedItemSpec
import com.switchr.app.mru.UsageResumeEvent
import com.switchr.app.mru.UsageStatsGateway
import com.switchr.app.mru.UsageStatsPermissionState
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class IconPackRepositoryTest {

    @Rule
    @JvmField
    val tempFolder = TemporaryFolder()

    private class FakeBitmap(
        val label: String,
        val widthPx: Int,
        val heightPx: Int,
        val pixels: IntArray,
    )

    private class FakeBitmapCodec : BitmapCodecPort<FakeBitmap> {
        override fun decodeFromBytes(
            bytes: ByteArray,
            expectedWidthPx: Int,
            expectedHeightPx: Int,
        ): RawBitmapData<FakeBitmap>? {
            val buf = ByteBuffer.wrap(bytes).order(ByteOrder.BIG_ENDIAN)
            if (bytes.size < 12) return null
            val labelLen = buf.getInt()
            if (labelLen < 0 || labelLen > 1024) return null
            val labelBytes = ByteArray(labelLen)
            buf.get(labelBytes)
            val w = buf.getInt()
            val h = buf.getInt()
            if (w <= 0 || h <= 0 || buf.remaining() != w * h * 4) return null
            val px = IntArray(w * h)
            for (i in px.indices) {
                px[i] = buf.getInt()
            }
            val bmp = FakeBitmap(String(labelBytes, Charsets.UTF_8), w, h, px)
            return RawBitmapData(bmp, w, h, px)
        }

        override fun encodeToBytes(bitmap: FakeBitmap): ByteArray {
            val labelBytes = bitmap.label.toByteArray(Charsets.UTF_8)
            val buf = ByteBuffer.allocate(12 + labelBytes.size + bitmap.pixels.size * 4)
                .order(ByteOrder.BIG_ENDIAN)
            buf.putInt(labelBytes.size)
            buf.put(labelBytes)
            buf.putInt(bitmap.widthPx)
            buf.putInt(bitmap.heightPx)
            for (p in bitmap.pixels) {
                buf.putInt(p)
            }
            return buf.array()
        }

        override fun estimateByteSize(bitmap: FakeBitmap, widthPx: Int, heightPx: Int): Long =
            (bitmap.pixels.size.toLong() * 4L).coerceAtLeast(256L)
    }

    private class FakePackGateway : ExternalIconPackGateway<FakeBitmap> {
        var packs: List<IconPackInfo> = emptyList()
        val filtersByPack = LinkedHashMap<String, AppFilterDefinition>()
        val searchableByPack = LinkedHashMap<String, Set<String>>()
        val drawablesByKey = LinkedHashMap<Pair<String, String>, RawBitmapData<FakeBitmap>>()
        val loadPackDrawableCalls = AtomicInteger(0)
        var onLoadDrawableHook: ((String, String) -> Unit)? = null

        override fun discoverInstalledIconPacks(): List<IconPackInfo> = packs

        override fun getPackVersionCode(packPackageName: String): Long? =
            packs.firstOrNull { it.packageName == packPackageName }?.versionCode

        override fun loadAppFilter(packPackageName: String): AppFilterDefinition =
            filtersByPack[packPackageName] ?: AppFilterDefinition.EMPTY

        override fun loadSearchableDrawableCatalog(
            packPackageName: String,
            appFilter: AppFilterDefinition,
        ): Set<String> = searchableByPack[packPackageName] ?: appFilter.referencedDrawables

        override fun hasPackDrawable(packPackageName: String, drawableName: String): Boolean =
            (packPackageName to drawableName) in drawablesByKey

        override fun loadPackDrawable(
            packPackageName: String,
            drawableName: String,
            targetSizePx: Int,
        ): RawBitmapData<FakeBitmap>? {
            loadPackDrawableCalls.incrementAndGet()
            onLoadDrawableHook?.invoke(packPackageName, drawableName)
            return drawablesByKey[packPackageName to drawableName]
        }
    }

    private class FakeSystemGateway : SystemAppIconGateway<FakeBitmap> {
        val versionCodes = LinkedHashMap<String, Long>()
        val icons = LinkedHashMap<String, RawBitmapData<FakeBitmap>>()
        val monochromeIcons = LinkedHashMap<String, RawBitmapData<FakeBitmap>>()
        var currentPalette: MonochromePalette = MonochromePalette.DEFAULT_LIGHT
        var renderByPalette: Boolean = false
        val observedPalettes = mutableListOf<MonochromePalette?>()
        var onBeforeLoadIconHook: ((String) -> Unit)? = null
        val loadCalls = AtomicInteger(0)

        override fun getInstalledAppVersionCode(packageName: String): Long? = versionCodes[packageName]

        override fun resolveMonochromePalette(): MonochromePalette = currentPalette

        override fun loadSystemAppIcon(
            packageName: String,
            activityName: String?,
            targetSizePx: Int,
            preferMonochrome: Boolean,
            monochromePalette: MonochromePalette?,
        ): RawBitmapData<FakeBitmap>? {
            loadCalls.incrementAndGet()
            synchronized(observedPalettes) {
                observedPalettes += monochromePalette
            }
            onBeforeLoadIconHook?.invoke(packageName)
            if (!preferMonochrome) {
                return icons[packageName]
            }
            if (renderByPalette) {
                val palette = monochromePalette ?: currentPalette
                val size = 16
                val px = IntArray(size * size) { idx ->
                    if (idx % 2 == 0) palette.backgroundArgb else palette.foregroundArgb
                }
                return RawBitmapData(
                    bitmap = FakeBitmap(
                        label = "mono_${packageName}_${palette.cacheToken}",
                        widthPx = size,
                        heightPx = size,
                        pixels = px,
                    ),
                    widthPx = size,
                    heightPx = size,
                    argbPixels = px,
                )
            }
            return monochromeIcons[packageName] ?: icons[packageName]
        }
    }

    private class FakePersistence(
        var config: IconPackPersistedConfig = IconPackPersistedConfig(),
    ) : IconPackPersistenceStore {
        var readError: Exception? = null
        var writeError: Exception? = null
        var readCount: Int = 0
        var writeCount: Int = 0

        override suspend fun readConfig(): IconPackPersistedConfig {
            readCount++
            readError?.let { throw it }
            return config
        }

        override suspend fun writeConfig(config: IconPackPersistedConfig) {
            writeCount++
            writeError?.let { throw it }
            this.config = config
        }
    }

    private class FakeCalendarDayProvider(
        var day: Int = 13,
        var tag: String = "cal20261213",
    ) : CalendarDayProvider {
        override fun currentDayOfMonth(): Int = day
        override fun currentCalendarTag(): String = tag
    }

    private fun solidBitmapData(
        label: String,
        argb: Int,
        size: Int = 16,
    ): RawBitmapData<FakeBitmap> {
        val px = IntArray(size * size) { argb }
        return RawBitmapData(FakeBitmap(label, size, size, px), size, size, px)
    }

    @Test
    fun diskHitOnFreshRepoAndEvictMemoryOnlyRestores2AAccentsAndPropagatesToMru() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val diskDir = File(tempFolder.root, "disk_hit_2a")
        val codec = FakeBitmapCodec()
        val packPkg = "com.example.pack"
        val chrome = "com.android.chrome"

        val packGateway = FakePackGateway().apply {
            packs = listOf(IconPackInfo(packPkg, "Example Pack", versionCode = 1L))
            filtersByPack[packPkg] = AppFilterDefinition(
                xmlOrigin = AppFilterXmlOrigin.RES_XML,
                exactItems = mapOf(NormalizedComponent(chrome, "$chrome.Main") to "ic_chrome"),
            )
            drawablesByKey[packPkg to "ic_chrome"] = solidBitmapData("pack_chrome", 0xFF00AAFF.toInt())
        }
        val sysGateway = FakeSystemGateway().apply {
            versionCodes[chrome] = 10L
            icons[chrome] = solidBitmapData("sys_chrome", 0xFFFF0000.toInt())
        }
        val persistence = FakePersistence(IconPackPersistedConfig(activePackPackageName = packPkg))

        // 1. Cold compute populates RAM + disk + resolvedAccentsByPackage
        val repo1 = IconPackRepository(
            packGateway = packGateway,
            systemGateway = sysGateway,
            bitmapCodec = codec,
            iconCompositor = PureJvmArgbIconCompositor { w, h, px -> FakeBitmap("composed", w, h, px) },
            persistence = persistence,
            diskCache = FileIconDiskCache(diskDir, codec),
            repositoryScope = backgroundScope,
            ioDispatcher = dispatcher,
            computeDispatcher = dispatcher,
            targetIconSizePx = 192,
        )
        val cold = repo1.resolveAppIcon(chrome, "$chrome.Main")!!
        assertEquals(CacheHitTier.COLD_COMPUTED, cold.cacheTier)
        assertEquals(IconResolutionOrigin.PACK_DEDICATED, cold.resolutionOrigin)
        assertEquals(1, packGateway.loadPackDrawableCalls.get())
        val expectedAccent = cold.accentColorArgb
        assertEquals(expectedAccent, repo1.state.value.resolvedAccentsByPackage[chrome])

        // 2. evictMemoryCacheOnly() purges RAM & resolvedAccentsByPackage while leaving disk warm;
        //    next resolve hits DISK_HIT with 0 gateway calls and restores resolvedAccentsByPackage!
        repo1.evictMemoryCacheOnly()
        assertNull(repo1.peekMemoryIcon(chrome, "$chrome.Main"))
        assertTrue(repo1.state.value.resolvedAccentsByPackage.isEmpty())

        val diskHit1 = repo1.resolveAppIcon(chrome, "$chrome.Main")!!
        assertEquals(CacheHitTier.DISK_HIT, diskHit1.cacheTier)
        assertEquals(1, packGateway.loadPackDrawableCalls.get())
        assertEquals(expectedAccent, diskHit1.accentColorArgb)
        assertEquals(expectedAccent, repo1.state.value.resolvedAccentsByPackage[chrome])

        // 3. Brand-new IconPackRepository over warm FileIconDiskCache hits DISK_HIT with 0 cold loads
        //    and restores 2A accent into MruEngine.
        val failingColdPackGateway = FakePackGateway().apply {
            packs = listOf(IconPackInfo(packPkg, "Example Pack", versionCode = 1L))
            filtersByPack[packPkg] = AppFilterDefinition(
                xmlOrigin = AppFilterXmlOrigin.RES_XML,
                exactItems = mapOf(NormalizedComponent(chrome, "$chrome.Main") to "ic_chrome"),
            )
            onLoadDrawableHook = { _, _ -> throw AssertionError("Cold pack drawable load must not run on DISK_HIT") }
        }
        val repo2 = IconPackRepository(
            packGateway = failingColdPackGateway,
            systemGateway = sysGateway,
            bitmapCodec = codec,
            iconCompositor = PureJvmArgbIconCompositor { w, h, px -> FakeBitmap("composed", w, h, px) },
            persistence = persistence,
            diskCache = FileIconDiskCache(diskDir, codec),
            repositoryScope = backgroundScope,
            ioDispatcher = dispatcher,
            computeDispatcher = dispatcher,
            targetIconSizePx = 192,
        )
        val freshDiskHit = repo2.resolveAppIcon(chrome, "$chrome.Main")!!
        assertEquals(CacheHitTier.DISK_HIT, freshDiskHit.cacheTier)
        assertEquals(expectedAccent, freshDiskHit.accentColorArgb)
        assertEquals(expectedAccent, repo2.state.value.resolvedAccentsByPackage[chrome])
        assertEquals(0, failingColdPackGateway.loadPackDrawableCalls.get())

        val mruEngine = MruEngine(
            catalog = object : LaunchableAppCatalog {
                override fun queryLaunchableApps(): CatalogSnapshot = CatalogSnapshot(
                    mapOf(chrome to LaunchableAppInfo(chrome, "$chrome.Main", "Chrome")),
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
                override suspend fun readState(): MruPersistedState =
                    MruPersistedState(mruEntries = listOf(MruEntry(chrome, "$chrome.Main", 1000L)))
                override suspend fun writeState(state: MruPersistedState) = Unit
                override suspend fun writeMruEntries(entries: List<MruEntry>) = Unit
            },
            engineScope = backgroundScope,
        )
        mruEngine.hydrate()
        mruEngine.updateAccentColors(repo2.state.value.resolvedAccentsByPackage)
        assertEquals(expectedAccent, mruEngine.state.value.leftSwitcherItems.single().accentColorArgb)
        mruEngine.close()
    }

    @Test
    fun calendarMidnightRolloverInvalidatesPeekMemoryIconWithoutIoAndReloadsNextDay() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val calPkg = "com.google.android.calendar"
        val packPkg = "com.example.pack"
        val codec = FakeBitmapCodec()
        val calendarProvider = FakeCalendarDayProvider(day = 13, tag = "cal20261213")
        val diskDir = File(tempFolder.root, "cal_rollover")
        var mainThreadIoTriggered = false

        val packGateway = FakePackGateway().apply {
            packs = listOf(IconPackInfo(packPkg, "Example Pack", 1L))
            filtersByPack[packPkg] = AppFilterDefinition(
                xmlOrigin = AppFilterXmlOrigin.ASSETS_XML,
                packageCalendars = mapOf(calPkg to CalendarIconRule("calendar_")),
            )
            drawablesByKey[packPkg to "calendar_13"] = solidBitmapData("day13", 0xFF1976D2.toInt())
            drawablesByKey[packPkg to "calendar_14"] = solidBitmapData("day14", 0xFFE64A19.toInt())
        }
        val repo = IconPackRepository(
            packGateway = packGateway,
            systemGateway = FakeSystemGateway().apply { versionCodes[calPkg] = 1L },
            bitmapCodec = codec,
            iconCompositor = PureJvmArgbIconCompositor { w, h, px -> FakeBitmap("composed", w, h, px) },
            persistence = FakePersistence(IconPackPersistedConfig(activePackPackageName = packPkg)),
            diskCache = FileIconDiskCache(diskDir, codec),
            calendarDayProvider = calendarProvider,
            mainThreadCheck = { mainThreadIoTriggered },
            repositoryScope = backgroundScope,
            ioDispatcher = dispatcher,
            computeDispatcher = dispatcher,
        )

        val day13 = repo.resolveAppIcon(calPkg, null)!!
        assertEquals("day13", day13.bitmap.label)
        assertEquals(IconResolutionOrigin.PACK_CALENDAR, day13.resolutionOrigin)

        // O(1) RAM peek even if mainThreadCheck is true (zero I/O violation!)
        mainThreadIoTriggered = true
        val peek13 = repo.peekMemoryIcon(calPkg, null)!!
        assertEquals("day13", peek13.bitmap.label)
        assertEquals(CacheHitTier.RAM_HIT, peek13.cacheTier)

        // Cross midnight -> peekMemoryIcon immediately returns null without I/O and evicts stale RAM entry
        calendarProvider.day = 14
        calendarProvider.tag = "cal20261214"
        assertNull(repo.peekMemoryIcon(calPkg, null))
        assertEquals(0L, repo.state.value.cacheMetrics.uiThreadIoViolations)

        mainThreadIoTriggered = false
        val day14 = repo.resolveAppIcon(calPkg, null)!!
        assertEquals("day14", day14.bitmap.label)
        assertEquals(CacheHitTier.COLD_COMPUTED, day14.cacheTier)
        assertEquals(0L, repo.state.value.cacheMetrics.uiThreadIoViolations)
    }

    @Test
    fun reactivePrewarmCoversAppPairsWithoutFeedbackLoops() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val appA = "com.app.a"
        val appB = "com.app.b"
        val appC = "com.app.c"
        val appD = "com.app.d"
        val packPkg = "com.example.pack"
        val codec = FakeBitmapCodec()

        val sysGateway = FakeSystemGateway().apply {
            for (pkg in listOf(appA, appB, appC, appD)) {
                versionCodes[pkg] = 1L
                icons[pkg] = solidBitmapData("sys_$pkg", 0xFF33AA55.toInt())
            }
        }
        val packGateway = FakePackGateway().apply {
            packs = listOf(IconPackInfo(packPkg, "Pack", 1L))
            filtersByPack[packPkg] = AppFilterDefinition(
                xmlOrigin = AppFilterXmlOrigin.RES_XML,
                exactItems = mapOf(
                    NormalizedComponent(appA, "$appA.Main") to "ic_a",
                    NormalizedComponent(appB, "$appB.Main") to "ic_b",
                ),
            )
            drawablesByKey[packPkg to "ic_a"] = solidBitmapData("pack_a", 0xFF1565C0.toInt())
            drawablesByKey[packPkg to "ic_b"] = solidBitmapData("pack_b", 0xFFD81B60.toInt())
        }

        val syncSupervisor = SupervisorJob(coroutineContext[Job])
        val syncScope = CoroutineScope(coroutineContext + syncSupervisor)
        val mruCatalog = object : LaunchableAppCatalog {
            override fun queryLaunchableApps(): CatalogSnapshot = CatalogSnapshot(
                listOf(appA, appB, appC, appD).associateWith {
                    LaunchableAppInfo(it, "$it.Main", it)
                },
            )
        }
        val mruEngine = MruEngine(
            catalog = mruCatalog,
            imeResolver = object : ImePackageResolver { override fun queryImePackages(): Set<String> = emptySet() },
            usageStatsGateway = object : UsageStatsGateway {
                override fun checkPermission(): UsageStatsPermissionState = UsageStatsPermissionState.DENIED
                override fun queryResumeEvents(beginEpochMs: Long, endEpochMs: Long): List<UsageResumeEvent> = emptyList()
            },
            persistence = object : MruPersistenceStore {
                var persisted = MruPersistedState(
                    mruEntries = listOf(MruEntry(appC, "$appC.Main", 1000L)),
                    pinnedApps = PinnedAppsConfig(
                        sharedPinned = listOf(PinnedItemSpec(appA, secondaryPackageName = appB)),
                    ),
                )
                override suspend fun readState(): MruPersistedState = persisted
                override suspend fun writeState(state: MruPersistedState) { persisted = state }
                override suspend fun writeMruEntries(entries: List<MruEntry>) {
                    persisted = persisted.copy(mruEntries = entries)
                }
            },
            engineScope = syncScope,
        )
        val repo = IconPackRepository(
            packGateway = packGateway,
            systemGateway = sysGateway,
            bitmapCodec = codec,
            iconCompositor = PureJvmArgbIconCompositor { w, h, px -> FakeBitmap("composed", w, h, px) },
            persistence = FakePersistence(IconPackPersistedConfig(activePackPackageName = packPkg)),
            diskCache = FileIconDiskCache(File(tempFolder.root, "prewarm"), codec),
            repositoryScope = syncScope,
            ioDispatcher = dispatcher,
            computeDispatcher = dispatcher,
        )

        val coordJob = IconPackMruPrewarmCoordinator.start(syncScope, mruEngine, repo)
        try {
            mruEngine.hydrate()
            repo.hydrate()
            advanceUntilIdle()

            // Primary AppPair (appA), Secondary AppPair (appB), and MRU (appC) all prewarmed!
            assertNotNull(repo.peekMemoryIcon(appA, "$appA.Main"))
            assertNotNull(repo.peekMemoryIcon(appB, null))
            assertNotNull(repo.peekMemoryIcon(appC, "$appC.Main"))
            assertNull(repo.peekMemoryIcon(appD, "$appD.Main"))

            val packLoadsAfterWave1 = packGateway.loadPackDrawableCalls.get()
            val sysLoadsAfterWave1 = sysGateway.loadCalls.get()

            // Verify MruEngine received accent propagation without triggering any feedback loop
            assertNotNull(mruEngine.state.value.leftSwitcherItems.first { it.packageName == appA }.accentColorArgb)
            advanceUntilIdle()
            assertEquals(packLoadsAfterWave1, packGateway.loadPackDrawableCalls.get())
            assertEquals(sysLoadsAfterWave1, sysGateway.loadCalls.get())

            // Structural change (new MRU appD) wakes coordinator and prewarms appD
            mruEngine.recordWindowStateChanged(
                eventType = com.switchr.app.trigger.WindowSnapshotAnalyzer.TYPE_WINDOW_STATE_CHANGED_EVENT,
                eventWindowId = 1,
                eventPackageName = appD,
            )
            advanceUntilIdle()
            assertNotNull(repo.peekMemoryIcon(appD, "$appD.Main"))
        } finally {
            coordJob.cancel()
            mruEngine.close()
            syncSupervisor.cancelAndJoin()
        }
    }

    @Test
    fun preHydrationSetAppOverrideHydratesFirstWithoutToctouAndRejectsInvalidInputs() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val packA = "com.pack.a"
        val appA = "com.app.a"
        val compA = NormalizedComponent(appA, "$appA.Main")
        val codec = FakeBitmapCodec()

        val packGateway = FakePackGateway().apply {
            packs = listOf(IconPackInfo(packA, "Pack A", 1L))
            drawablesByKey[packA to "ic_alt"] = solidBitmapData("alt", 0xFF00FF00.toInt())
        }
        val persistence = FakePersistence(IconPackPersistedConfig(activePackPackageName = packA))

        val repo = IconPackRepository(
            packGateway = packGateway,
            systemGateway = FakeSystemGateway(),
            bitmapCodec = codec,
            iconCompositor = PureJvmArgbIconCompositor { w, h, px -> FakeBitmap("c", w, h, px) },
            persistence = persistence,
            diskCache = FileIconDiskCache(File(tempFolder.root, "toctou"), codec),
            repositoryScope = backgroundScope,
            ioDispatcher = dispatcher,
            computeDispatcher = dispatcher,
        )

        // Calling setAppOverride BEFORE hydrate() must hydrate first under stateMutex and accept ic_alt
        val okRes = repo.setAppOverride(compA, AppIconOverride.CustomPackDrawable(packA, "ic_alt"))
        assertEquals(IconPackMutationResult.Committed, okRes)
        assertTrue(repo.state.value.isHydrated)
        assertEquals(
            AppIconOverride.CustomPackDrawable(packA, "ic_alt"),
            repo.state.value.overrides[compA],
        )

        val writesBeforeReject = persistence.writeCount
        assertTrue(
            repo.setAppOverride(compA, AppIconOverride.CustomPackDrawable(packA, "missing_drawable"))
                is IconPackMutationResult.ValidationRejected,
        )
        assertTrue(
            repo.setAppOverride(compA, AppIconOverride.CustomPackDrawable("com.other.pack", "ic_alt"))
                is IconPackMutationResult.ValidationRejected,
        )
        assertTrue(
            repo.setActiveIconPack("   ") is IconPackMutationResult.ValidationRejected,
        )
        val rejectedEvilDrawable = try {
            AppIconOverride.CustomPackDrawable(packA, "../evil")
            false
        } catch (_: IllegalArgumentException) {
            true
        }
        assertTrue("CustomPackDrawable must reject path-traversal drawableName", rejectedEvilDrawable)
        assertEquals(writesBeforeReject, persistence.writeCount)

        // Pre-hydration readError returns PersistenceFailed without touching disk
        val failingReadStore = FakePersistence(IconPackPersistedConfig(activePackPackageName = packA)).apply {
            readError = IOException("read_failed")
        }
        val failingRepo = IconPackRepository(
            packGateway = packGateway,
            systemGateway = FakeSystemGateway(),
            bitmapCodec = codec,
            iconCompositor = PureJvmArgbIconCompositor { w, h, px -> FakeBitmap("c", w, h, px) },
            persistence = failingReadStore,
            diskCache = FileIconDiskCache(File(tempFolder.root, "toctou_fail"), codec),
            repositoryScope = backgroundScope,
            ioDispatcher = dispatcher,
            computeDispatcher = dispatcher,
        )
        assertTrue(
            failingRepo.setAppOverride(compA, AppIconOverride.ForceSystemDefault)
                is IconPackMutationResult.PersistenceFailed,
        )
        assertEquals(0, failingReadStore.writeCount)
        assertFalse(failingRepo.state.value.isHydrated)
        assertTrue(failingRepo.state.value.isPersistenceDegraded)
    }

    @Test
    fun singleFlightEpochTokenPreventsStaleJoinAndStaleDiskRamAccentPoisoning() {
        val executor = Executors.newFixedThreadPool(4)
        val dispatcher = executor.asCoroutineDispatcher()
        val supervisor = SupervisorJob()
        val scope = CoroutineScope(supervisor + dispatcher)
        try {
            runBlocking {
                val packA = "com.pack.a"
                val appA = "com.app.a"
                val compA = NormalizedComponent(appA, "$appA.Main")
                val codec = FakeBitmapCodec()
                val diskDir = File(tempFolder.root, "single_flight")
                val diskCache = FileIconDiskCache(diskDir, codec)

                val enteredOrigLatch = CountDownLatch(1)
                val releaseOrigLatch = CountDownLatch(1)

                val packGateway = FakePackGateway().apply {
                    packs = listOf(IconPackInfo(packA, "Pack A", 1L))
                    filtersByPack[packA] = AppFilterDefinition(
                        xmlOrigin = AppFilterXmlOrigin.RES_XML,
                        exactItems = mapOf(compA to "ic_orig"),
                    )
                    drawablesByKey[packA to "ic_orig"] = solidBitmapData("orig", 0xFFFF0000.toInt())
                    drawablesByKey[packA to "ic_gold"] = solidBitmapData("gold", 0xFFFFD700.toInt())
                    onLoadDrawableHook = { _, drawableName ->
                        if (drawableName == "ic_orig") {
                            enteredOrigLatch.countDown()
                            assertTrue(releaseOrigLatch.await(5, TimeUnit.SECONDS))
                        }
                    }
                }
                val repo = IconPackRepository(
                    packGateway = packGateway,
                    systemGateway = FakeSystemGateway().apply { versionCodes[appA] = 1L },
                    bitmapCodec = codec,
                    iconCompositor = PureJvmArgbIconCompositor { w, h, px -> FakeBitmap("c", w, h, px) },
                    persistence = FakePersistence(IconPackPersistedConfig(activePackPackageName = packA)),
                    diskCache = diskCache,
                    repositoryScope = scope,
                    ioDispatcher = dispatcher,
                    computeDispatcher = dispatcher,
                )

                // Coroutine 1 starts slow resolve (ic_orig)
                val job1 = async(dispatcher) { repo.resolveAppIcon(appA, "$appA.Main") }
                assertTrue(enteredOrigLatch.await(5, TimeUnit.SECONDS))

                // While Coroutine 1 is blocked mid-flight, user sets override -> ic_gold
                assertEquals(
                    IconPackMutationResult.Committed,
                    repo.setAppOverride(compA, AppIconOverride.CustomPackDrawable(packA, "ic_gold")),
                )

                // Coroutine 2 resolves immediately without joining Coroutine 1's Deferred
                val res2 = repo.resolveAppIcon(appA, "$appA.Main")!!
                assertEquals("gold", res2.bitmap.label)
                assertEquals(IconResolutionOrigin.OVERRIDE_PACK_DRAWABLE, res2.resolutionOrigin)
                val goldAccent = res2.accentColorArgb

                // Release Coroutine 1 -> returns cleanly without poisoning RAM, disk, or resolvedAccentsByPackage
                releaseOrigLatch.countDown()
                val res1 = job1.await()!!
                assertEquals("orig", res1.bitmap.label)

                assertEquals("gold", repo.peekMemoryIcon(appA, "$appA.Main")?.bitmap?.label)
                assertEquals(goldAccent, repo.state.value.resolvedAccentsByPackage[appA])

                // Verify stale ic_orig disk key was never written
                val staleKey = IconCacheKey(
                    packageName = appA,
                    activityName = "$appA.Main",
                    targetAppVersionCode = 1L,
                    packIdentity = "PACK:$packA@1:s=${1.0f.toRawBits()}:m=0",
                    overrideIdentity = IconCacheKey.OVERRIDE_AUTO,
                    calendarTag = IconCacheKey.STATIC_CALENDAR_TAG,
                    targetSizePx = IconPackRepository.DEFAULT_TARGET_ICON_SIZE_PX,
                )
                assertNull(diskCache.read(staleKey))
            }
        } finally {
            supervisor.cancel()
            executor.shutdownNow()
        }
    }

    @Test
    fun offlinePackReconciliationReplacingVsUninstallOverridesFallbackAndIoRollback() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val packA = "com.pack.a"
        val appA = "com.app.a"
        val appB = "com.app.b"
        val compA = NormalizedComponent(appA, "$appA.Main")
        val compB = NormalizedComponent(appB, "$appB.Main")
        val codec = FakeBitmapCodec()

        val packGateway = FakePackGateway().apply {
            packs = listOf(IconPackInfo(packA, "Pack A", versionCode = 1L))
            filtersByPack[packA] = AppFilterDefinition(
                xmlOrigin = AppFilterXmlOrigin.RES_XML,
                exactItems = mapOf(compA to "ic_a_default"),
                iconMasks = listOf("corrupt_mask"),
            )
            drawablesByKey[packA to "ic_gold"] = solidBitmapData("gold", 0xFFFFD700.toInt())
            drawablesByKey[packA to "ic_a_default"] = solidBitmapData("a_def", 0xFF00BFA5.toInt())
            drawablesByKey[packA to "corrupt_mask"] = solidBitmapData("corrupt", 0xFF000000.toInt())
        }
        val sysGateway = FakeSystemGateway().apply {
            versionCodes[appA] = 1L
            versionCodes[appB] = 1L
            icons[appA] = solidBitmapData("sys_a", 0xFF222222.toInt())
            icons[appB] = solidBitmapData("sys_b", 0xFF7B1FA2.toInt())
        }
        val persistence = FakePersistence(
            IconPackPersistedConfig(
                activePackPackageName = packA,
                overrides = mapOf(
                    compA to AppIconOverride.CustomPackDrawable(packA, "ic_gold"),
                    compB to AppIconOverride.ForceSystemDefault,
                ),
            ),
        )
        val repo = IconPackRepository(
            packGateway = packGateway,
            systemGateway = sysGateway,
            bitmapCodec = codec,
            iconCompositor = PureJvmArgbIconCompositor { w, h, px -> FakeBitmap("c", w, h, px) },
            persistence = persistence,
            diskCache = FileIconDiskCache(File(tempFolder.root, "lifecycle"), codec),
            repositoryScope = backgroundScope,
            ioDispatcher = dispatcher,
            computeDispatcher = dispatcher,
        )
        repo.hydrate()

        // 1. Corrupt mask producing 0 visible pixels degrades cleanly to SYSTEM_FALLBACK (with ForceSystem removed on appB)
        assertEquals(IconPackMutationResult.Committed, repo.clearAppOverride(compB))
        val maskedFallback = repo.resolveAppIcon(appB, "$appB.Main")!!
        assertEquals(IconResolutionOrigin.SYSTEM_FALLBACK, maskedFallback.resolutionOrigin)
        assertEquals("sys_b", maskedFallback.bitmap.label)

        // 2. Pack update in-place (replacing = true) drops "ic_gold" -> override kept & overrideFallbackActive = true
        packGateway.packs = listOf(IconPackInfo(packA, "Pack A", versionCode = 2L))
        packGateway.drawablesByKey.remove(packA to "ic_gold")
        repo.onPackagesUnavailable(listOf(packA), replacing = true)
        repo.onPackagesAvailable(listOf(packA), replacing = true)
        assertEquals(packA, repo.state.value.activePackPackageName)
        assertTrue(compA in repo.state.value.overrides)

        val fallbackResolved = repo.resolveAppIcon(appA, "$appA.Main")!!
        assertTrue(fallbackResolved.overrideFallbackActive)
        assertEquals(IconResolutionOrigin.PACK_DEDICATED, fallbackResolved.resolutionOrigin)
        assertEquals("a_def", fallbackResolved.bitmap.label)

        // 3. Persistence IOException rollback leaves memory, accents, and DataStore intact
        persistence.writeError = IOException("disk_full")
        val rollbackRes = repo.setThemedMonochromeFallback(true)
        assertTrue(rollbackRes is IconPackMutationResult.PersistenceFailed)
        assertFalse(repo.state.value.themedMonochromeFallback)
        assertFalse(persistence.config.themedMonochromeFallback)
        assertNotNull(repo.state.value.resolvedAccentsByPackage[appA])
        persistence.writeError = null

        // 4. Uninstalling appA prunes compA override and purges appA accent
        repo.onPackageRemoved(appA)
        assertFalse(compA in repo.state.value.overrides)
        assertNull(repo.state.value.resolvedAccentsByPackage[appA])

        // 5. Offline uninstall of packA reconciled by refreshInstalledPacks()
        assertEquals(
            IconPackMutationResult.Committed,
            repo.setAppOverride(compB, AppIconOverride.CustomPackDrawable(packA, "ic_a_default")),
        )
        packGateway.packs = emptyList()
        val reconciled = repo.refreshInstalledPacks()
        assertNull(reconciled.activePackPackageName)
        assertTrue(reconciled.overrides.isEmpty())
        assertTrue(reconciled.resolvedAccentsByPackage.isEmpty())
    }

    @Test
    fun realDataStorePersistsAndRecoversFromProtobufCorruption() = runTest {
        val storeFile = File(tempFolder.root, "ds/switchr_icon_packs.preferences_pb")
        val packA = "com.pack.a"
        val compA = NormalizedComponent("com.app.a", "com.app.a.Main")
        val compB = NormalizedComponent("com.app.b", "com.app.b.Main")

        val job1 = SupervisorJob()
        val scope1 = CoroutineScope(job1 + Dispatchers.IO)
        val ds1 = createFileBackedIconPackDataStore(storeFile, scope1)
        val store1 = DataStoreIconPackPersistence(ds1)
        val expected = IconPackPersistedConfig(
            activePackPackageName = packA,
            themedMonochromeFallback = true,
            overrides = mapOf(
                compA to AppIconOverride.CustomPackDrawable(packA, "ic_custom"),
                compB to AppIconOverride.ForceSystemDefault,
            ),
        )
        store1.writeConfig(expected)
        job1.cancelAndJoin()

        val job2 = SupervisorJob()
        val scope2 = CoroutineScope(job2 + Dispatchers.IO)
        val ds2 = createFileBackedIconPackDataStore(storeFile, scope2)
        val readBack = DataStoreIconPackPersistence(ds2).readConfig()
        assertEquals(expected, readBack)
        job2.cancelAndJoin()

        // Corrupt protobuf file heals via ReplaceFileCorruptionHandler
        storeFile.writeBytes(byteArrayOf(0x00, 0xFF.toByte(), 0x42, 0x13))
        val job3 = SupervisorJob()
        val scope3 = CoroutineScope(job3 + Dispatchers.IO)
        val ds3 = createFileBackedIconPackDataStore(storeFile, scope3)
        val recovered = DataStoreIconPackPersistence(ds3).readConfig()
        assertEquals(IconPackPersistedConfig(), recovered)
        job3.cancelAndJoin()
    }

    @Test
    fun lightToDarkToLightTransitionInvalidatesPeekWithoutIoUpdates2AAccentsAndHitsDiskOnReturn() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val pkg = "com.android.chrome"
        val act = "$pkg.Main"
        val codec = FakeBitmapCodec()
        val diskDir = File(tempFolder.root, "mono_light_dark_light")
        var mainThreadIoTriggered = false

        val lightA = MonochromePalette(0xFFCCE5FF.toInt(), 0xFF0055CC.toInt())
        val darkA = MonochromePalette(0xFF3E1F0D.toInt(), 0xFFFFB480.toInt())
        val darkB = MonochromePalette(0xFF28193D.toInt(), 0xFFD9C2FF.toInt())

        val sysGateway = FakeSystemGateway().apply {
            versionCodes[pkg] = 5L
            icons[pkg] = solidBitmapData("std_$pkg", 0xFFE53935.toInt())
            currentPalette = lightA
            renderByPalette = true
        }
        val persistence = FakePersistence(IconPackPersistedConfig(themedMonochromeFallback = true))
        val repo = IconPackRepository(
            packGateway = FakePackGateway(),
            systemGateway = sysGateway,
            bitmapCodec = codec,
            iconCompositor = PureJvmArgbIconCompositor { w, h, px -> FakeBitmap("c", w, h, px) },
            persistence = persistence,
            diskCache = FileIconDiskCache(diskDir, codec),
            mainThreadCheck = { mainThreadIoTriggered },
            repositoryScope = backgroundScope,
            ioDispatcher = dispatcher,
            computeDispatcher = dispatcher,
        )

        val mruEngine = MruEngine(
            catalog = object : LaunchableAppCatalog {
                override fun queryLaunchableApps(): CatalogSnapshot = CatalogSnapshot(
                    mapOf(pkg to LaunchableAppInfo(pkg, act, "Chrome")),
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
                override suspend fun readState(): MruPersistedState =
                    MruPersistedState(mruEntries = listOf(MruEntry(pkg, act, 1000L)))
                override suspend fun writeState(state: MruPersistedState) = Unit
                override suspend fun writeMruEntries(entries: List<MruEntry>) = Unit
            },
            engineScope = backgroundScope,
        )
        mruEngine.hydrate()

        // 1. Cold resolve in Light A
        val coldLight = repo.resolveAppIcon(pkg, act)!!
        assertEquals(CacheHitTier.COLD_COMPUTED, coldLight.cacheTier)
        assertEquals(1, sysGateway.loadCalls.get())
        assertEquals(lightA, sysGateway.observedPalettes.last())
        assertEquals("mono_${pkg}_${lightA.cacheToken}", coldLight.bitmap.label)
        assertEquals(lightA, repo.state.value.activeMonochromePalette)
        val accentLightA = coldLight.accentColorArgb
        assertEquals(accentLightA, repo.state.value.resolvedAccentsByPackage[pkg])
        mruEngine.updateAccentColors(repo.state.value.resolvedAccentsByPackage)
        assertEquals(accentLightA, mruEngine.state.value.leftSwitcherItems.single().accentColorArgb)

        // O(1) UI-thread RAM peek hits in Light A
        mainThreadIoTriggered = true
        val peekLight = repo.peekMemoryIcon(pkg, act)!!
        assertEquals(CacheHitTier.RAM_HIT, peekLight.cacheTier)
        assertEquals("mono_${pkg}_${lightA.cacheToken}", peekLight.bitmap.label)
        assertEquals(0L, repo.state.value.cacheMetrics.uiThreadIoViolations)

        // 2. System switches to Dark A -> peekMemoryIcon evicts stale Light A immediately with 0 I/O
        sysGateway.currentPalette = darkA
        assertNull(repo.peekMemoryIcon(pkg, act))
        assertEquals(0L, repo.state.value.cacheMetrics.uiThreadIoViolations)

        // 3. refreshSystemThemePalette clears RAM + 2A accents (preserving disk), recomputes Dark A
        mainThreadIoTriggered = false
        val darkRefreshed = repo.refreshSystemThemePalette()
        assertEquals(darkA, darkRefreshed.activeMonochromePalette)
        assertTrue(darkRefreshed.resolvedAccentsByPackage.isEmpty())
        assertEquals(0, darkRefreshed.cacheMetrics.ramEntries)

        val coldDark = repo.resolveAppIcon(pkg, act)!!
        assertEquals(CacheHitTier.COLD_COMPUTED, coldDark.cacheTier)
        assertEquals(2, sysGateway.loadCalls.get())
        assertEquals(darkA, sysGateway.observedPalettes.last())
        assertEquals("mono_${pkg}_${darkA.cacheToken}", coldDark.bitmap.label)
        val accentDarkA = coldDark.accentColorArgb
        assertNotEquals(accentLightA, accentDarkA)
        assertEquals(accentDarkA, repo.state.value.resolvedAccentsByPackage[pkg])
        mruEngine.updateAccentColors(repo.state.value.resolvedAccentsByPackage)
        assertEquals(accentDarkA, mruEngine.state.value.leftSwitcherItems.single().accentColorArgb)

        // 4. Return Dark A -> Light A achieves DISK_HIT with 0 cold loads and restores Light A 2A accent
        sysGateway.currentPalette = lightA
        val backLightSnap = repo.refreshSystemThemePalette()
        assertEquals(lightA, backLightSnap.activeMonochromePalette)
        assertTrue(backLightSnap.resolvedAccentsByPackage.isEmpty())

        val diskLight = repo.resolveAppIcon(pkg, act)!!
        assertEquals(CacheHitTier.DISK_HIT, diskLight.cacheTier)
        assertEquals(2, sysGateway.loadCalls.get())
        assertEquals("mono_${pkg}_${lightA.cacheToken}", diskLight.bitmap.label)
        assertEquals(accentLightA, diskLight.accentColorArgb)
        assertEquals(accentLightA, repo.state.value.resolvedAccentsByPackage[pkg])
        mruEngine.updateAccentColors(repo.state.value.resolvedAccentsByPackage)
        assertEquals(accentLightA, mruEngine.state.value.leftSwitcherItems.single().accentColorArgb)

        // 5. Same palette refresh (e.g. orientation change) is a strict no-op
        val genBeforeNoop = repo.state.value.generation
        val noopSnap = repo.refreshSystemThemePalette()
        assertEquals(genBeforeNoop, noopSnap.generation)
        assertNotNull(repo.peekMemoryIcon(pkg, act))
        assertEquals(2, sysGateway.loadCalls.get())

        // 6. Disabling monochrome clears activeMonochromePalette; subsequent palette change is no-op
        assertEquals(IconPackMutationResult.Committed, repo.setThemedMonochromeFallback(false))
        assertNull(repo.state.value.activeMonochromePalette)
        val stdIcon = repo.resolveAppIcon(pkg, act)!!
        assertEquals("std_$pkg", stdIcon.bitmap.label)
        val genStd = repo.state.value.generation
        val loadsStd = sysGateway.loadCalls.get()

        sysGateway.currentPalette = darkB
        val noopDisabled = repo.refreshSystemThemePalette()
        assertEquals(genStd, noopDisabled.generation)
        assertNull(noopDisabled.activeMonochromePalette)
        assertNotNull(repo.peekMemoryIcon(pkg, act))
        assertEquals(loadsStd, sysGateway.loadCalls.get())

        mruEngine.close()
    }

    @Test
    fun prewarmCoordinatorReactsToWallpaperPaletteChangeWithoutLoops() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val appA = "com.app.a"
        val actA = "$appA.Main"
        val codec = FakeBitmapCodec()

        val wallpaperA = MonochromePalette(0xFFCCE5FF.toInt(), 0xFF0055CC.toInt())
        val wallpaperB = MonochromePalette(0xFFC8F7DC.toInt(), 0xFF0D7A43.toInt())

        val sysGateway = FakeSystemGateway().apply {
            versionCodes[appA] = 1L
            icons[appA] = solidBitmapData("std_$appA", 0xFF444444.toInt())
            currentPalette = wallpaperA
            renderByPalette = true
        }

        val syncSupervisor = SupervisorJob(coroutineContext[Job])
        val syncScope = CoroutineScope(coroutineContext + syncSupervisor)
        val mruEngine = MruEngine(
            catalog = object : LaunchableAppCatalog {
                override fun queryLaunchableApps(): CatalogSnapshot = CatalogSnapshot(
                    mapOf(appA to LaunchableAppInfo(appA, actA, "App A")),
                )
            },
            imeResolver = object : ImePackageResolver { override fun queryImePackages(): Set<String> = emptySet() },
            usageStatsGateway = object : UsageStatsGateway {
                override fun checkPermission(): UsageStatsPermissionState = UsageStatsPermissionState.DENIED
                override fun queryResumeEvents(beginEpochMs: Long, endEpochMs: Long): List<UsageResumeEvent> = emptyList()
            },
            persistence = object : MruPersistenceStore {
                override suspend fun readState(): MruPersistedState =
                    MruPersistedState(mruEntries = listOf(MruEntry(appA, actA, 1000L)))
                override suspend fun writeState(state: MruPersistedState) = Unit
                override suspend fun writeMruEntries(entries: List<MruEntry>) = Unit
            },
            engineScope = syncScope,
        )
        val repo = IconPackRepository(
            packGateway = FakePackGateway(),
            systemGateway = sysGateway,
            bitmapCodec = codec,
            iconCompositor = PureJvmArgbIconCompositor { w, h, px -> FakeBitmap("c", w, h, px) },
            persistence = FakePersistence(IconPackPersistedConfig(themedMonochromeFallback = true)),
            diskCache = FileIconDiskCache(File(tempFolder.root, "prewarm_palette"), codec),
            repositoryScope = syncScope,
            ioDispatcher = dispatcher,
            computeDispatcher = dispatcher,
        )

        val coordJob = IconPackMruPrewarmCoordinator.start(syncScope, mruEngine, repo)
        try {
            mruEngine.hydrate()
            repo.hydrate()
            advanceUntilIdle()

            assertEquals(1, sysGateway.loadCalls.get())
            assertEquals("mono_${appA}_${wallpaperA.cacheToken}", repo.peekMemoryIcon(appA, actA)?.bitmap?.label)
            val accentA = mruEngine.state.value.leftSwitcherItems.single().accentColorArgb
            assertNotNull(accentA)

            // Idling confirms zero feedback loops
            advanceUntilIdle()
            assertEquals(1, sysGateway.loadCalls.get())

            // Rotation (same palette) triggers zero reloads
            repo.refreshSystemThemePalette()
            advanceUntilIdle()
            assertEquals(1, sysGateway.loadCalls.get())

            // Wallpaper B changes PrewarmStructuralKey.activeMonochromePalette -> prewarms once & updates MRU accent
            sysGateway.currentPalette = wallpaperB
            repo.refreshSystemThemePalette()
            advanceUntilIdle()

            assertEquals(2, sysGateway.loadCalls.get())
            assertEquals("mono_${appA}_${wallpaperB.cacheToken}", repo.peekMemoryIcon(appA, actA)?.bitmap?.label)
            val accentB = mruEngine.state.value.leftSwitcherItems.single().accentColorArgb
            assertNotNull(accentB)
            assertNotEquals(accentA, accentB)

            // No further loops after convergence
            advanceUntilIdle()
            assertEquals(2, sysGateway.loadCalls.get())
        } finally {
            coordJob.cancel()
            mruEngine.close()
            syncSupervisor.cancelAndJoin()
        }
    }

    @Test
    fun midFlightThemeChangeUsesCapturedPaletteConsistentlyAndNeverPoisonsRamOrDisk() {
        val executor = Executors.newFixedThreadPool(4)
        val dispatcher = executor.asCoroutineDispatcher()
        val supervisor = SupervisorJob()
        val scope = CoroutineScope(supervisor + dispatcher)
        try {
            runBlocking {
                val appA = "com.app.a"
                val actA = "$appA.Main"
                val codec = FakeBitmapCodec()
                val diskDir = File(tempFolder.root, "midflight_palette")
                val diskCache = FileIconDiskCache(diskDir, codec)

                val lightA = MonochromePalette(0xFFCCE5FF.toInt(), 0xFF0055CC.toInt())
                val darkA = MonochromePalette(0xFF3E1F0D.toInt(), 0xFFFFB480.toInt())

                val enteredLightLatch = CountDownLatch(1)
                val releaseLightLatch = CountDownLatch(1)
                val blockFirstLoad = AtomicInteger(1)

                val sysGateway = FakeSystemGateway().apply {
                    versionCodes[appA] = 1L
                    currentPalette = lightA
                    renderByPalette = true
                    onBeforeLoadIconHook = {
                        if (blockFirstLoad.getAndDecrement() == 1) {
                            enteredLightLatch.countDown()
                            assertTrue(releaseLightLatch.await(5, TimeUnit.SECONDS))
                        }
                    }
                }
                val repo = IconPackRepository(
                    packGateway = FakePackGateway(),
                    systemGateway = sysGateway,
                    bitmapCodec = codec,
                    iconCompositor = PureJvmArgbIconCompositor { w, h, px -> FakeBitmap("c", w, h, px) },
                    persistence = FakePersistence(IconPackPersistedConfig(themedMonochromeFallback = true)),
                    diskCache = diskCache,
                    repositoryScope = scope,
                    ioDispatcher = dispatcher,
                    computeDispatcher = dispatcher,
                )

                val job1 = async(dispatcher) { repo.resolveAppIcon(appA, actA) }
                assertTrue(enteredLightLatch.await(5, TimeUnit.SECONDS))

                // Theme flips to Dark A mid-flight
                sysGateway.currentPalette = darkA
                val refreshed = repo.refreshSystemThemePalette()
                assertEquals(darkA, refreshed.activeMonochromePalette)

                // Release slow Light A load -> must render with captured Light A (no mismatch) and not poison RAM/disk/accents
                releaseLightLatch.countDown()
                val res1 = job1.await()!!
                assertEquals("mono_${appA}_${lightA.cacheToken}", res1.bitmap.label)
                assertEquals(lightA, sysGateway.observedPalettes.first())
                assertNull(repo.peekMemoryIcon(appA, actA))
                assertTrue(repo.state.value.resolvedAccentsByPackage.isEmpty())

                val staleLightKey = IconCacheKey(
                    packageName = appA,
                    activityName = actA,
                    targetAppVersionCode = 1L,
                    packIdentity = IconCacheKey.buildPackIdentity(
                        activePackPackageName = null,
                        activePackVersionCode = null,
                        scaleFactorRawBits = AppFilterDefinition.DEFAULT_SCALE_FACTOR.toRawBits(),
                        forceSystemOverride = false,
                        themedMonochromeFallback = true,
                        monochromePalette = lightA,
                    ),
                    overrideIdentity = IconCacheKey.OVERRIDE_AUTO,
                    calendarTag = IconCacheKey.STATIC_CALENDAR_TAG,
                    targetSizePx = IconPackRepository.DEFAULT_TARGET_ICON_SIZE_PX,
                )
                assertNull(diskCache.read(staleLightKey))

                // Next resolve computes Dark A cleanly
                val res2 = repo.resolveAppIcon(appA, actA)!!
                assertEquals("mono_${appA}_${darkA.cacheToken}", res2.bitmap.label)
                assertEquals(res2.accentColorArgb, repo.state.value.resolvedAccentsByPackage[appA])
            }
        } finally {
            supervisor.cancel()
            executor.shutdownNow()
        }
    }

    @Test
    fun setThemedMonochromeFallbackPersistenceFailureRollsBackPaletteAndRam() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val pkg = "com.app.a"
        val act = "$pkg.Main"
        val codec = FakeBitmapCodec()
        val lightA = MonochromePalette(0xFFCCE5FF.toInt(), 0xFF0055CC.toInt())

        val sysGateway = FakeSystemGateway().apply {
            versionCodes[pkg] = 1L
            icons[pkg] = solidBitmapData("std_$pkg", 0xFFFF0000.toInt())
            currentPalette = lightA
            renderByPalette = true
        }
        val persistence = FakePersistence(IconPackPersistedConfig(themedMonochromeFallback = true))
        val repo = IconPackRepository(
            packGateway = FakePackGateway(),
            systemGateway = sysGateway,
            bitmapCodec = codec,
            iconCompositor = PureJvmArgbIconCompositor { w, h, px -> FakeBitmap("c", w, h, px) },
            persistence = persistence,
            diskCache = FileIconDiskCache(File(tempFolder.root, "mono_rollback"), codec),
            repositoryScope = backgroundScope,
            ioDispatcher = dispatcher,
            computeDispatcher = dispatcher,
        )

        val resolved = repo.resolveAppIcon(pkg, act)!!
        assertEquals("mono_${pkg}_${lightA.cacheToken}", resolved.bitmap.label)

        persistence.writeError = IOException("disk_full")
        val failRes = repo.setThemedMonochromeFallback(false)
        assertTrue(failRes is IconPackMutationResult.PersistenceFailed)
        assertTrue(repo.state.value.themedMonochromeFallback)
        assertEquals(lightA, repo.state.value.activeMonochromePalette)
        assertTrue(persistence.config.themedMonochromeFallback)
        assertEquals("mono_${pkg}_${lightA.cacheToken}", repo.peekMemoryIcon(pkg, act)?.bitmap?.label)
        assertEquals(resolved.accentColorArgb, repo.state.value.resolvedAccentsByPackage[pkg])
    }

    @Test
    fun loadActivePackDrawablePreviewResolvesSafelyWithZeroUiIoAndHandlesCounterexamples() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val packPkg = "com.pack.delta"
        val codec = FakeBitmapCodec()
        val packGateway = FakePackGateway().apply {
            packs = listOf(IconPackInfo(packPkg, "Delta", versionCode = 5L))
            drawablesByKey[packPkg to "ic_chrome"] = solidBitmapData("pack_chrome", 0xFF4285F4.toInt())
        }
        val persistence = FakePersistence(IconPackPersistedConfig(activePackPackageName = null))
        val repo = IconPackRepository(
            packGateway = packGateway,
            systemGateway = FakeSystemGateway(),
            bitmapCodec = codec,
            iconCompositor = PureJvmArgbIconCompositor { w, h, px -> FakeBitmap("c", w, h, px) },
            persistence = persistence,
            diskCache = FileIconDiskCache(File(tempFolder.root, "preview_cache"), codec),
            repositoryScope = backgroundScope,
            ioDispatcher = dispatcher,
            computeDispatcher = dispatcher,
        )

        // Counterexample 1: no active pack -> returns null without querying pack drawables
        assertNull(repo.loadActivePackDrawablePreview("ic_chrome"))
        assertEquals(0, packGateway.loadPackDrawableCalls.get())

        // Activate pack -> resolves valid & @drawable/-prefixed drawables with 0 UI-thread I/O violations
        assertTrue(repo.setActiveIconPack(packPkg) is IconPackMutationResult.Committed)
        val preview = repo.loadActivePackDrawablePreview("ic_chrome")
        assertNotNull(preview)
        assertEquals("pack_chrome", preview!!.label)
        assertEquals("pack_chrome", repo.loadActivePackDrawablePreview("@drawable/ic_chrome")?.label)
        assertEquals(0L, repo.state.value.cacheMetrics.uiThreadIoViolations)

        // Counterexample 2: invalid / traversal identifiers rejected cleanly before gateway I/O
        val callsBeforeInvalid = packGateway.loadPackDrawableCalls.get()
        assertNull(repo.loadActivePackDrawablePreview("../bad"))
        assertNull(repo.loadActivePackDrawablePreview(""))
        assertNull(repo.loadActivePackDrawablePreview("sub/dir"))
        assertEquals(callsBeforeInvalid, packGateway.loadPackDrawableCalls.get())

        // Counterexample 3: missing drawable in active pack or pack uninstalled -> returns null safely
        assertNull(repo.loadActivePackDrawablePreview("ic_nonexistent"))
        packGateway.packs = emptyList()
        packGateway.drawablesByKey.clear()
        assertNull(repo.loadActivePackDrawablePreview("ic_chrome"))
    }

    @Test
    fun workProfileBadgingAnd2DOverrideInvalidatesAllProfilesWithSelectiveUninstall() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val pkg = "com.slack"
        val act = "$pkg.MainActivity"
        val comp = ComponentInfoParser.normalizeComponentOrNull(pkg, act)!!
        val codec = FakeBitmapCodec()

        val sysGateway = object : SystemAppIconGateway<FakeBitmap> {
            override fun getInstalledAppVersionCode(packageName: String): Long? = 1L

            override fun loadSystemAppIcon(
                packageName: String,
                activityName: String?,
                targetSizePx: Int,
                preferMonochrome: Boolean,
                monochromePalette: MonochromePalette?,
            ): RawBitmapData<FakeBitmap>? = loadSystemAppIcon(
                packageName = packageName,
                activityName = activityName,
                targetSizePx = targetSizePx,
                preferMonochrome = preferMonochrome,
                monochromePalette = monochromePalette,
                userId = AppProfileKey.PERSONAL_USER_ID,
            )

            override fun loadSystemAppIcon(
                packageName: String,
                activityName: String?,
                targetSizePx: Int,
                preferMonochrome: Boolean,
                monochromePalette: MonochromePalette?,
                userId: Int,
            ): RawBitmapData<FakeBitmap>? {
                val base = solidBitmapData("sys_${packageName}_u$userId", if (userId == 10) 0xFF00AAFF.toInt() else 0xFFFF5500.toInt())
                return applyUserBadgeIfNeeded(base, userId)
            }

            override fun applyUserBadgeIfNeeded(
                raw: RawBitmapData<FakeBitmap>,
                userId: Int,
            ): RawBitmapData<FakeBitmap> {
                if (userId <= 0) return raw
                val px = raw.argbPixels.copyOf()
                px[0] = 0xFF123456.toInt()
                return RawBitmapData(
                    bitmap = FakeBitmap("badged_${raw.bitmap.label}_u$userId", raw.widthPx, raw.heightPx, px),
                    widthPx = raw.widthPx,
                    heightPx = raw.heightPx,
                    argbPixels = px,
                )
            }
        }
        val packPkg = "com.pack.worktest"
        val packGateway = FakePackGateway().apply {
            packs = listOf(IconPackInfo(packPkg, "WorkPack", 2L))
            filtersByPack[packPkg] = AppFilterDefinition(
                xmlOrigin = AppFilterXmlOrigin.RES_XML,
                exactItems = mapOf(comp to "ic_slack_pack"),
                referencedDrawables = setOf("ic_slack_pack", "ic_slack_alt"),
            )
            drawablesByKey[packPkg to "ic_slack_pack"] = solidBitmapData("pack_slack", 0xFF22CC44.toInt())
            drawablesByKey[packPkg to "ic_slack_alt"] = solidBitmapData("pack_slack_alt", 0xFFAA33DD.toInt())
        }
        val diskDir = File(tempFolder.root, "work_profile_2d")
        val diskCache = FileIconDiskCache(diskDir, codec)
        val persistence = FakePersistence(IconPackPersistedConfig(activePackPackageName = packPkg))
        val repo = IconPackRepository(
            packGateway = packGateway,
            systemGateway = sysGateway,
            bitmapCodec = codec,
            iconCompositor = PureJvmArgbIconCompositor { w, h, px -> FakeBitmap("c", w, h, px) },
            persistence = persistence,
            diskCache = diskCache,
            repositoryScope = backgroundScope,
            ioDispatcher = dispatcher,
            computeDispatcher = dispatcher,
        )

        val personalResolved = repo.resolveAppIcon(pkg, act, userId = 0)!!
        val workResolved = repo.resolveAppIcon(pkg, act, userId = 10)!!
        assertEquals("pack_slack", personalResolved.bitmap.label)
        assertEquals("badged_pack_slack_u10", workResolved.bitmap.label)
        assertEquals(personalResolved.accentColorArgb, repo.state.value.resolvedAccentsByApp[AppProfileKey(pkg, 0)])
        assertEquals(workResolved.accentColorArgb, repo.state.value.resolvedAccentsByApp[AppProfileKey(pkg, 10)])

        // Setting 2D override invalidates RAM + disk across BOTH u0 and u10
        assertEquals(
            IconPackMutationResult.Committed,
            repo.setAppOverride(comp, AppIconOverride.CustomPackDrawable(packPkg, "ic_slack_alt")),
        )
        assertNull(repo.peekMemoryIcon(pkg, act, userId = 0))
        assertNull(repo.peekMemoryIcon(pkg, act, userId = 10))
        val icacheFilesAfterSet = diskDir.listFiles { _, name -> name.endsWith(".icache") }?.toList().orEmpty()
        assertTrue(icacheFilesAfterSet.isEmpty())

        assertEquals("pack_slack_alt", repo.resolveAppIcon(pkg, act, userId = 0)?.bitmap?.label)
        assertEquals("badged_pack_slack_alt_u10", repo.resolveAppIcon(pkg, act, userId = 10)?.bitmap?.label)

        // Uninstalling u10 with retainOverrides=true clears ONLY u10 RAM+disk while preserving u0 cache & 2D override!
        repo.onPackageRemoved(pkg, userId = 10, retainOverrides = true)
        assertNull(repo.peekMemoryIcon(pkg, act, userId = 10))
        assertEquals("pack_slack_alt", repo.peekMemoryIcon(pkg, act, userId = 0)?.bitmap?.label)
        assertTrue(comp in repo.state.value.overrides)
        assertTrue(diskDir.listFiles { _, name -> name.startsWith(IconCacheFilenameEncoder.pkgPrefix(pkg, 10)) }.isNullOrEmpty())
        assertFalse(diskDir.listFiles { _, name -> name.startsWith(IconCacheFilenameEncoder.pkgPrefix(pkg, 0)) }.isNullOrEmpty())

        // Clearing 2D override invalidates both u0 and any known u10 caches cleanly
        assertEquals(
            IconPackMutationResult.Committed,
            repo.clearAppOverride(comp),
        )
        assertNull(repo.peekMemoryIcon(pkg, act, userId = 0))
        assertTrue(diskDir.listFiles { _, name -> name.endsWith(".icache") }.isNullOrEmpty())
    }

    @Test
    fun shapeAndLegacyReshapeInvalidationRollsBackOnErrorAndOrdersPackMaskWithFinalWorkBadge() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val diskDir = File(tempFolder.root, "shape_2f_repo")
        val codec = FakeBitmapCodec()
        val packPkg = "com.pack.mixed"
        val appPkg = "com.demo.app"
        val appAct = "com.demo.app.Main"
        val trace = mutableListOf<String>()

        val sysGateway = object : SystemAppIconGateway<FakeBitmap> {
            override fun getInstalledAppVersionCode(packageName: String): Long = 10L

            override fun loadSystemAppIcon(
                packageName: String,
                activityName: String?,
                targetSizePx: Int,
                preferMonochrome: Boolean,
                monochromePalette: MonochromePalette?,
            ): RawBitmapData<FakeBitmap>? = solidBitmapData("sys_legacy_$packageName", 0xFF335577.toInt())

            override fun loadSystemAppIcon(
                packageName: String,
                activityName: String?,
                targetSizePx: Int,
                preferMonochrome: Boolean,
                monochromePalette: MonochromePalette?,
                userId: Int,
                iconShape: IconShapeSpec,
                legacyReshapeMode: LegacyIconReshapeMode,
                applyIconShape: Boolean,
                applyUserBadge: Boolean,
            ): RawBitmapData<FakeBitmap>? {
                trace += "sys:u=$userId:shape=$applyIconShape:badge=$applyUserBadge:sh=${iconShape.preset}:lr=$legacyReshapeMode"
                return solidBitmapData(
                    "sys_${iconShape.preset}_${legacyReshapeMode}_s=${applyIconShape}_b=${applyUserBadge}",
                    0xFF335577.toInt(),
                )
            }

            override fun reshapePackComposedIcon(
                raw: RawBitmapData<FakeBitmap>,
                iconShape: IconShapeSpec,
                legacyReshapeMode: LegacyIconReshapeMode,
            ): RawBitmapData<FakeBitmap> {
                trace += "reshapeComposed:${iconShape.preset}:$legacyReshapeMode"
                val px = raw.argbPixels.copyOf()
                return RawBitmapData(
                    bitmap = FakeBitmap("reshaped_${raw.bitmap.label}_${iconShape.preset}_$legacyReshapeMode", raw.widthPx, raw.heightPx, px),
                    widthPx = raw.widthPx,
                    heightPx = raw.heightPx,
                    argbPixels = px,
                )
            }

            override fun applyUserBadgeIfNeeded(
                raw: RawBitmapData<FakeBitmap>,
                userId: Int,
            ): RawBitmapData<FakeBitmap> {
                if (userId <= 0) return raw
                trace += "badge:u=$userId:after=${raw.bitmap.label}"
                val px = raw.argbPixels.copyOf()
                px[px.lastIndex] = 0xFFFF8800.toInt()
                return RawBitmapData(
                    bitmap = FakeBitmap("badged_${raw.bitmap.label}_u$userId", raw.widthPx, raw.heightPx, px),
                    widthPx = raw.widthPx,
                    heightPx = raw.heightPx,
                    argbPixels = px,
                )
            }
        }

        val packGateway = object : ExternalIconPackGateway<FakeBitmap> {
            private val packs = listOf(IconPackInfo(packPkg, "MixedPack", 3L))
            private val filter = AppFilterDefinition(
                xmlOrigin = AppFilterXmlOrigin.RES_XML,
                iconBacks = listOf("icon_back"),
                iconMasks = listOf("icon_mask"),
                scaleFactor = 0.8f,
                referencedDrawables = setOf("icon_back", "icon_mask"),
            )

            override fun discoverInstalledIconPacks(): List<IconPackInfo> = packs
            override fun getPackVersionCode(packPackageName: String): Long? = 3L
            override fun loadAppFilter(packPackageName: String): AppFilterDefinition = filter
            override fun loadSearchableDrawableCatalog(packPackageName: String, appFilter: AppFilterDefinition): Set<String> =
                filter.referencedDrawables

            override fun hasPackDrawable(packPackageName: String, drawableName: String): Boolean =
                drawableName == "icon_back" || drawableName == "icon_mask"

            override fun loadPackDrawable(
                packPackageName: String,
                drawableName: String,
                targetSizePx: Int,
            ): RawBitmapData<FakeBitmap>? = when (drawableName) {
                "icon_back" -> solidBitmapData("icon_back", 0xFF102030.toInt())
                "icon_mask" -> solidBitmapData("icon_mask", 0xFF000000.toInt())
                else -> null
            }

            override fun loadPackDrawable(
                packPackageName: String,
                drawableName: String,
                targetSizePx: Int,
                iconShape: IconShapeSpec,
                legacyReshapeMode: LegacyIconReshapeMode,
            ): RawBitmapData<FakeBitmap>? {
                trace += "packDrawable:$drawableName:${iconShape.preset}:$legacyReshapeMode"
                return loadPackDrawable(packPackageName, drawableName, targetSizePx)
            }
        }

        val persistence = FakePersistence(IconPackPersistedConfig(activePackPackageName = packPkg))
        val diskCache = FileIconDiskCache(diskDir, codec)
        val repo = IconPackRepository(
            packGateway = packGateway,
            systemGateway = sysGateway,
            bitmapCodec = codec,
            iconCompositor = PureJvmArgbIconCompositor { w, h, px -> FakeBitmap("composed", w, h, px) },
            persistence = persistence,
            diskCache = diskCache,
            repositoryScope = backgroundScope,
            ioDispatcher = dispatcher,
            computeDispatcher = dispatcher,
        )

        // 1. PACK_MASK_COMPOSED under default OFF: raw baseIcon (no shape, no badge), NO reshapeComposed, Work badge strictly last
        trace.clear()
        val composedOff = repo.resolveAppIcon(appPkg, appAct, userId = 10)!!
        assertEquals(IconResolutionOrigin.PACK_MASK_COMPOSED, composedOff.resolutionOrigin)
        assertEquals(0xFFFF8800.toInt(), composedOff.bitmap.pixels.last())
        assertTrue(trace.any { it.startsWith("sys:u=10:shape=false:badge=false:") })
        assertFalse(trace.any { it.startsWith("reshapeComposed:") })
        assertTrue(trace.last().startsWith("badge:u=10:"))
        assertFalse(diskDir.listFiles { _, n -> n.endsWith(".icache") }.isNullOrEmpty())

        // 2. Write failure on setIconShape must roll back cleanly leaving RAM, disk, and state intact
        persistence.writeError = IOException("disk full")
        val failedShape = repo.setIconShape(IconShapeSpec(preset = IconShapePreset.FLOWER))
        assertTrue(failedShape is IconPackMutationResult.PersistenceFailed)
        assertEquals(IconShapeSpec.DEFAULT, repo.state.value.iconShape)
        assertNotNull(repo.peekMemoryIcon(appPkg, appAct, userId = 10))
        assertFalse(diskDir.listFiles { _, n -> n.endsWith(".icache") }.isNullOrEmpty())

        // 3. Successful setIconShape + setLegacyReshapeMode(AUTO) invalidates RAM+disk and runs reshapeComposed before badge
        persistence.writeError = null
        assertEquals(
            IconPackMutationResult.Committed,
            repo.setIconShape(IconShapeSpec(preset = IconShapePreset.FLOWER)),
        )
        assertNull(repo.peekMemoryIcon(appPkg, appAct, userId = 10))
        assertTrue(diskDir.listFiles { _, n -> n.endsWith(".icache") }.isNullOrEmpty())
        assertEquals(IconShapePreset.FLOWER, repo.state.value.iconShape.preset)

        assertEquals(
            IconPackMutationResult.Committed,
            repo.setLegacyReshapeMode(LegacyIconReshapeMode.AUTO),
        )
        assertEquals(LegacyIconReshapeMode.AUTO, repo.state.value.legacyReshapeMode)

        trace.clear()
        val composedAuto = repo.resolveAppIcon(appPkg, appAct, userId = 10)!!
        assertEquals(IconResolutionOrigin.PACK_MASK_COMPOSED, composedAuto.resolutionOrigin)
        assertEquals(0xFFFF8800.toInt(), composedAuto.bitmap.pixels.last())
        val baseIdx = trace.indexOfFirst { it.startsWith("sys:u=10:shape=false:badge=false:") }
        val reshapeIdx = trace.indexOfFirst { it == "reshapeComposed:FLOWER:AUTO" }
        val badgeIdx = trace.indexOfFirst { it.startsWith("badge:u=10:after=reshaped_composed_FLOWER_AUTO") }
        assertTrue("Expected baseIcon -> reshapeComposed -> Work badge order in $trace", baseIdx >= 0 && reshapeIdx > baseIdx && badgeIdx > reshapeIdx)

        // 4. ALWAYS mode also runs reshapeComposed before final Work badge
        assertEquals(
            IconPackMutationResult.Committed,
            repo.setLegacyReshapeMode(LegacyIconReshapeMode.ALWAYS),
        )
        trace.clear()
        val composedAlways = repo.resolveAppIcon(appPkg, appAct, userId = 10)!!
        assertEquals(IconResolutionOrigin.PACK_MASK_COMPOSED, composedAlways.resolutionOrigin)
        assertTrue(trace.contains("reshapeComposed:FLOWER:ALWAYS"))
        assertTrue(trace.last().startsWith("badge:u=10:after=reshaped_composed_FLOWER_ALWAYS"))
    }

    @Test
    fun staleColdResolutionAfterIconShapeChangeIsDiscardedFromRamAndDisk() {
        val pool = Executors.newFixedThreadPool(2)
        try {
            runBlocking {
                val execDispatcher = pool.asCoroutineDispatcher()
                val diskDir = File(tempFolder.root, "shape_race")
                val codec = FakeBitmapCodec()
                val pkg = "com.race.app"
                val act = "com.race.app.Main"
                val enteredColdLoad = CountDownLatch(1)
                val releaseColdLoad = CountDownLatch(1)

                val sysGateway = FakeSystemGateway().apply {
                    versionCodes[pkg] = 5L
                    icons[pkg] = solidBitmapData("old_round_icon", 0xFF11AA22.toInt())
                    onBeforeLoadIconHook = { targetPkg ->
                        if (targetPkg == pkg && releaseColdLoad.count > 0L) {
                            enteredColdLoad.countDown()
                            assertTrue(releaseColdLoad.await(5, TimeUnit.SECONDS))
                        }
                    }
                }
                val persistence = FakePersistence()
                val diskCache = FileIconDiskCache(diskDir, codec)
                val repoScope = CoroutineScope(SupervisorJob() + execDispatcher)
                val repo = IconPackRepository(
                    packGateway = FakePackGateway(),
                    systemGateway = sysGateway,
                    bitmapCodec = codec,
                    iconCompositor = PureJvmArgbIconCompositor { w, h, px -> FakeBitmap("c", w, h, px) },
                    persistence = persistence,
                    diskCache = diskCache,
                    repositoryScope = repoScope,
                    ioDispatcher = execDispatcher,
                    computeDispatcher = execDispatcher,
                )

                val coldJob = async(execDispatcher) { repo.resolveAppIcon(pkg, act) }
                assertTrue(enteredColdLoad.await(5, TimeUnit.SECONDS))

                // Concurrent shape mutation advances globalGeneration while cold resolve is suspended
                assertEquals(
                    IconPackMutationResult.Committed,
                    repo.setIconShape(IconShapeSpec(preset = IconShapePreset.HEXAGON_POINTY)),
                )
                releaseColdLoad.countDown()
                coldJob.await()

                // Stale ROUND icon must not pollute RAM or disk under the new HEXAGON_POINTY state
                assertNull(repo.peekMemoryIcon(pkg, act))
                assertTrue(diskDir.listFiles { _, n -> n.endsWith(".icache") }.isNullOrEmpty())
                repoScope.coroutineContext[Job]?.cancelAndJoin()
            }
        } finally {
            pool.shutdownNow()
        }
    }

    @Test
    fun customShapePreferencesCodecPreservesV1CompatibilityAndV2PerCornerRoundtrip() = runTest {
        val v1OnlyPrefs = mutablePreferencesOf(
            IconPackPreferencesCodec.KEY_ICON_SHAPE_PRESET to IconShapePreset.CUSTOM.name,
            IconPackPreferencesCodec.KEY_CUSTOM_CORNER_FAMILY to CustomCornerFamily.CUT.name,
            IconPackPreferencesCodec.KEY_CUSTOM_CORNERS_LINKED to false,
            IconPackPreferencesCodec.KEY_CUSTOM_CORNER_GLOBAL to 0.30f,
            IconPackPreferencesCodec.KEY_CUSTOM_CORNER_TL to 0.75f,
            IconPackPreferencesCodec.KEY_CUSTOM_CORNER_TR to 0.25f,
            IconPackPreferencesCodec.KEY_CUSTOM_CORNER_BR to 0.60f,
            IconPackPreferencesCodec.KEY_CUSTOM_CORNER_BL to 0.10f,
        )
        val decodedV1 = IconPackPreferencesCodec.decodeConfig(v1OnlyPrefs)
        assertEquals(IconShapePreset.CUSTOM, decodedV1.iconShape.preset)
        assertEquals(CustomCornerFamily.CUT, decodedV1.iconShape.custom.effectiveTopLeftFamily)
        assertNull(decodedV1.iconShape.custom.topLeftFamily)
        assertEquals(0.75f, decodedV1.iconShape.custom.effectiveTopLeft, 0.0001f)
        assertEquals(CustomIconShapeSpec.DEFAULT_CURVE_TENSION, decodedV1.iconShape.custom.curveTension, 0.0001f)

        val v2Config = IconPackPersistedConfig(
            iconShape = IconShapeSpec(
                preset = IconShapePreset.CUSTOM,
                custom = CustomIconShapeSpec(
                    cornerFamily = CustomCornerFamily.ROUNDED,
                    cornersLinked = false,
                    globalCornerSize = 0.40f,
                    topLeft = 0.90f,
                    topRight = 0.20f,
                    bottomRight = 0.85f,
                    bottomLeft = 0.15f,
                    topLeftFamily = CustomCornerFamily.ROUNDED,
                    topRightFamily = CustomCornerFamily.SQUARE,
                    bottomRightFamily = CustomCornerFamily.CUT,
                    bottomLeftFamily = CustomCornerFamily.ROUNDED,
                    curveTension = 0.88f,
                ),
            ),
            legacyReshapeMode = LegacyIconReshapeMode.ALWAYS,
        )
        val dsFile = File(tempFolder.root, "icon_pack_v2.preferences_pb")
        val dataStore = createFileBackedIconPackDataStore(dsFile, backgroundScope)
        val persistence = DataStoreIconPackPersistence(dataStore)
        persistence.writeConfig(v2Config)
        val reloaded = persistence.readConfig()
        assertEquals(v2Config, reloaded)

        // Writing config with null per-corner family must remove v2 keys cleanly
        val linkedConfig = IconPackPersistedConfig(
            iconShape = IconShapeSpec(
                preset = IconShapePreset.CUSTOM,
                custom = CustomIconShapeSpec.fromShape(IconShapeSpec(preset = IconShapePreset.SQUIRCLE)),
            ),
        )
        persistence.writeConfig(linkedConfig)
        val reloadedLinked = persistence.readConfig()
        assertEquals(linkedConfig, reloadedLinked)
        assertNull(reloadedLinked.iconShape.custom.topLeftFamily)
        assertEquals(CustomCornerFamily.ROUNDED, IconPackPreferencesCodec.decodeConfig(emptyPreferences()).iconShape.custom.cornerFamily)
    }

    @Test
    fun customShapePreferencesCodecPreservesV2ToCornersAndRoundtripsV3OrganicPebbleUnderTurkishLocale() = runTest {
        val v2PrefsNoV3Keys = mutablePreferencesOf(
            IconPackPreferencesCodec.KEY_ICON_SHAPE_PRESET to IconShapePreset.CUSTOM.name,
            IconPackPreferencesCodec.KEY_CUSTOM_CORNER_FAMILY to CustomCornerFamily.ROUNDED.name,
            IconPackPreferencesCodec.KEY_CUSTOM_CORNERS_LINKED to false,
            IconPackPreferencesCodec.KEY_CUSTOM_CORNER_GLOBAL to 0.35f,
            IconPackPreferencesCodec.KEY_CUSTOM_CORNER_TL to 0.80f,
            IconPackPreferencesCodec.KEY_CUSTOM_CORNER_TR to 0.25f,
            IconPackPreferencesCodec.KEY_CUSTOM_CORNER_BR to 0.70f,
            IconPackPreferencesCodec.KEY_CUSTOM_CORNER_BL to 0.15f,
            IconPackPreferencesCodec.KEY_CUSTOM_FAMILY_TL to CustomCornerFamily.CUT.name,
            IconPackPreferencesCodec.KEY_CUSTOM_CURVE_TENSION to 0.72f,
        )
        val decodedV2 = IconPackPreferencesCodec.decodeConfig(v2PrefsNoV3Keys)
        assertEquals(CustomShapeBaseMode.CORNERS, decodedV2.iconShape.custom.baseMode)
        assertEquals(CustomIconShapeSpec.DEFAULT_ORGANIC_SQUASH, decodedV2.iconShape.custom.organicSquash, 0.0001f)
        assertEquals(CustomIconShapeSpec.DEFAULT_ORGANIC_ASYMMETRY, decodedV2.iconShape.custom.organicAsymmetry, 0.0001f)
        assertEquals(CustomIconShapeSpec.DEFAULT_ORGANIC_ROTATION, decodedV2.iconShape.custom.organicRotation, 0.0001f)
        assertTrue(decodedV2.iconShape.cacheToken.startsWith("CUSTOM_C800_"))

        val corruptedV3Prefs = mutablePreferencesOf(
            IconPackPreferencesCodec.KEY_ICON_SHAPE_PRESET to IconShapePreset.CUSTOM.name,
            IconPackPreferencesCodec.KEY_CUSTOM_BASE_MODE to "not_a_mode",
            IconPackPreferencesCodec.KEY_CUSTOM_ORGANIC_SQUASH to Float.NaN,
            IconPackPreferencesCodec.KEY_CUSTOM_ORGANIC_ASYMMETRY to 2.5f,
            IconPackPreferencesCodec.KEY_CUSTOM_ORGANIC_ROTATION to -1.2f,
        )
        val sanitized = IconPackPreferencesCodec.decodeConfig(corruptedV3Prefs).iconShape.custom
        assertEquals(CustomShapeBaseMode.CORNERS, sanitized.baseMode)
        assertEquals(CustomIconShapeSpec.DEFAULT_ORGANIC_SQUASH, sanitized.organicSquash, 0.0001f)
        assertEquals(1.0f, sanitized.organicAsymmetry, 0.0001f)
        assertEquals(0.0f, sanitized.organicRotation, 0.0001f)

        val previousLocale = Locale.getDefault()
        Locale.setDefault(Locale.forLanguageTag("tr"))
        try {
            val v3PebbleConfig = IconPackPersistedConfig(
                iconShape = IconShapeSpec(
                    preset = IconShapePreset.CUSTOM,
                    custom = CustomIconShapeSpec(
                        cornerFamily = CustomCornerFamily.CUT,
                        cornersLinked = false,
                        globalCornerSize = 0.30f,
                        topLeft = 0.65f,
                        topRight = 0.25f,
                        bottomRight = 0.55f,
                        bottomLeft = 0.15f,
                        curveTension = 0.77f,
                        baseMode = CustomShapeBaseMode.ORGANIC_PEBBLE,
                        organicSquash = 0.18f,
                        organicAsymmetry = 0.82f,
                        organicRotation = 0.37f,
                    ),
                ),
            )
            val dsFile = File(tempFolder.root, "icon_pack_v3_pebble.preferences_pb")
            val dataStore = createFileBackedIconPackDataStore(dsFile, backgroundScope)
            val persistence = DataStoreIconPackPersistence(dataStore)
            persistence.writeConfig(v3PebbleConfig)
            val reloaded = persistence.readConfig()
            assertEquals(v3PebbleConfig, reloaded)
            assertEquals(CustomShapeBaseMode.ORGANIC_PEBBLE, reloaded.iconShape.custom.baseMode)
            assertEquals("CUSTOM_PEBBLE_S180_A820_R370", reloaded.iconShape.cacheToken)
        } finally {
            Locale.setDefault(previousLocale)
        }
    }

    @Test
    fun setIconShapeOrganicPebbleRollsBackRamAndDiskCacheOnPersistenceError() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val diskDir = File(tempFolder.root, "pebble_rollback_disk")
        val codec = FakeBitmapCodec()
        val appPkg = "com.example.pebble.rollback"
        val appAct = "com.example.pebble.rollback.Main"
        val sysGateway = FakeSystemGateway().apply {
            versionCodes[appPkg] = 3L
            icons[appPkg] = solidBitmapData("pebble_rb", 0xFF3399CC.toInt())
        }
        val persistence = FakePersistence(IconPackPersistedConfig())
        val diskCache = FileIconDiskCache(diskDir, codec)
        val repo = IconPackRepository(
            packGateway = FakePackGateway(),
            systemGateway = sysGateway,
            bitmapCodec = codec,
            iconCompositor = PureJvmArgbIconCompositor { w, h, px -> FakeBitmap("c", w, h, px) },
            persistence = persistence,
            diskCache = diskCache,
            repositoryScope = backgroundScope,
            ioDispatcher = dispatcher,
            computeDispatcher = dispatcher,
        )

        assertNotNull(repo.resolveAppIcon(appPkg, appAct))
        val cachedFilesBefore = diskDir.listFiles { _, n -> n.endsWith(".icache") }?.toList().orEmpty()
        assertFalse(cachedFilesBefore.isEmpty())

        persistence.writeError = IOException("simulated disk failure")
        val pebbleSpec = IconShapeSpec(
            preset = IconShapePreset.CUSTOM,
            custom = CustomIconShapeSpec(
                baseMode = CustomShapeBaseMode.ORGANIC_PEBBLE,
                organicSquash = 0.15f,
                organicAsymmetry = 0.70f,
                organicRotation = 0.40f,
            ),
        )
        val result = repo.setIconShape(pebbleSpec)
        assertTrue(result is IconPackMutationResult.PersistenceFailed)
        assertEquals(IconShapeSpec.DEFAULT, repo.state.value.iconShape)
        assertNotNull(repo.peekMemoryIcon(appPkg, appAct))
        val cachedFilesAfter = diskDir.listFiles { _, n -> n.endsWith(".icache") }?.toList().orEmpty()
        assertEquals(cachedFilesBefore.map { it.name }.sorted(), cachedFilesAfter.map { it.name }.sorted())
    }
}
