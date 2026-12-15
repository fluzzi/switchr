package com.switchr.app.iconpack

import com.switchr.app.model.AppProfileKey
import com.switchr.app.model.SwitcherItemModel
import com.switchr.app.mru.MruEngine
import com.switchr.app.mru.MruRuntimeSnapshot
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext

/**
 * Pure JVM snapshot hub exposed by SwitchrAccessibilityService.companion without retaining
 * IconPackRepository, Context, Bitmap, or Drawable instances.
 */
class IconPackRuntimeHub {
    val stateFlow: MutableStateFlow<IconPackRuntimeSnapshot> =
        MutableStateFlow(IconPackRuntimeSnapshot())

    fun publishSnapshot(snapshot: IconPackRuntimeSnapshot) {
        stateFlow.value = snapshot
    }
}

internal data class InFlightCacheToken(
    val cacheKey: IconCacheKey,
    val globalGeneration: Long,
    val packageEpoch: Long,
)

/**
 * Pure JVM coordinator bridging MruEngine and IconPackRepository without feedback loops.
 */
internal object IconPackMruPrewarmCoordinator {
    fun buildTargets(mruSnapshot: MruRuntimeSnapshot): Set<IconResolveRequest> {
        val targets = LinkedHashSet<IconResolveRequest>()
        fun collectItem(item: SwitcherItemModel) {
            targets += IconResolveRequest(
                packageName = item.packageName,
                activityName = item.activityName,
                userId = item.userId,
            )
            val secondary = item.secondaryPackageName
            if (secondary != null) {
                targets += IconResolveRequest(
                    packageName = secondary,
                    activityName = null,
                    userId = item.secondaryUserId,
                )
            }
        }
        mruSnapshot.leftSwitcherItems.forEach(::collectItem)
        mruSnapshot.rightSwitcherItems.forEach(::collectItem)
        mruSnapshot.quickSwitchTarget?.let(::collectItem)
        return java.util.Set.copyOf(targets)
    }

    fun <TBitmap> start(
        scope: CoroutineScope,
        mruEngine: MruEngine,
        iconPackRepo: IconPackRepository<TBitmap>,
        isSessionValid: () -> Boolean = { true },
    ): Job = scope.launch {
        launch {
            iconPackRepo.state.collect { iconSnap ->
                if (isSessionValid() && iconSnap.isHydrated) {
                    mruEngine.updateAccentColors(iconSnap.resolvedAccentsByPackage)
                    mruEngine.updateAccentColorsByApp(iconSnap.resolvedAccentsByApp)
                }
            }
        }
        launch {
            combine(mruEngine.state, iconPackRepo.state) { mruSnap, iconSnap ->
                if (!mruSnap.isHydrated || !iconSnap.isHydrated) {
                    null
                } else {
                    PrewarmStructuralKey(
                        targets = buildTargets(mruSnap),
                        activePackPackageName = iconSnap.activePackPackageName,
                        activePackVersionCode = iconSnap.activePackInfo?.versionCode,
                        themedMonochromeFallback = iconSnap.themedMonochromeFallback,
                        overrides = iconSnap.overrides,
                        calendarTag = iconPackRepo.currentCalendarTag(),
                        activeMonochromePalette = iconSnap.activeMonochromePalette,
                        iconShape = iconSnap.iconShape,
                        legacyReshapeMode = iconSnap.legacyReshapeMode,
                    )
                }
            }
                .filterNotNull()
                .distinctUntilChanged()
                .collect { structuralKey ->
                    if (isSessionValid() && structuralKey.targets.isNotEmpty()) {
                        iconPackRepo.prewarmPackages(structuralKey.targets)
                    }
                }
        }
    }
}

class IconPackRepository<TBitmap>(
    private val ownPackageName: String = DEFAULT_OWN_PACKAGE_NAME,
    private val packGateway: ExternalIconPackGateway<TBitmap>,
    private val systemGateway: SystemAppIconGateway<TBitmap>,
    private val bitmapCodec: BitmapCodecPort<TBitmap>,
    private val iconCompositor: IconCompositorPort<TBitmap>,
    private val persistence: IconPackPersistenceStore,
    private val diskCache: IconDiskCachePort<TBitmap>,
    private val homePackagesProvider: () -> Set<String> = { emptySet() },
    private val calendarDayProvider: CalendarDayProvider = CalendarDayProvider.SystemCalendarDayProvider,
    private val mainThreadCheck: MainThreadCheck = MainThreadCheck { false },
    private val repositoryScope: CoroutineScope,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val computeDispatcher: CoroutineDispatcher = Dispatchers.Default,
    maxMemoryCacheBytes: Long = DEFAULT_MAX_MEMORY_CACHE_BYTES,
    private val targetIconSizePx: Int = DEFAULT_TARGET_ICON_SIZE_PX,
    private val onSnapshotPublished: (IconPackRuntimeSnapshot) -> Unit = {},
    private val onErrorLogger: (String, Exception) -> Unit = { _, _ -> },
) {
    init {
        require(ownPackageName.isNotBlank() && ownPackageName == ownPackageName.trim()) {
            "ownPackageName must be non-blank and trimmed"
        }
        require(targetIconSizePx in MIN_ICON_SIZE_PX..MAX_ICON_SIZE_PX) {
            "targetIconSizePx ($targetIconSizePx) must be in $MIN_ICON_SIZE_PX..$MAX_ICON_SIZE_PX"
        }
        require(maxMemoryCacheBytes > 0L) {
            "maxMemoryCacheBytes ($maxMemoryCacheBytes) must be > 0"
        }
    }

    private data class ColdRawResolution<TBitmap>(
        val raw: RawBitmapData<TBitmap>,
        val origin: IconResolutionOrigin,
        val overrideFallbackActive: Boolean,
    )

    private val stateMutex = Mutex()
    private val mutableState = MutableStateFlow(IconPackRuntimeSnapshot())
    val state: StateFlow<IconPackRuntimeSnapshot> = mutableState.asStateFlow()

    private val latestRamKeyByComponent = ConcurrentHashMap<String, IconCacheKey>()
    private val latestRamKeyByPackage = ConcurrentHashMap<String, IconCacheKey>()
    private val uiThreadIoViolationCount = AtomicLong(0L)

    private val memoryCache = IconMemoryLruCache<IconCacheKey, CachedAppIcon<TBitmap>>(
        maxBytes = maxMemoryCacheBytes,
        sizeOfBytes = { _, entry ->
            bitmapCodec.estimateByteSize(entry.bitmap, entry.widthPx, entry.heightPx)
                .coerceAtLeast(1L)
        },
        onEvict = { evictedKey, _ ->
            if (evictedKey.activityName.isNotEmpty()) {
                latestRamKeyByComponent.remove(
                    ramComponentKey(evictedKey.packageName, evictedKey.activityName, evictedKey.userId),
                    evictedKey,
                )
            }
            latestRamKeyByPackage.remove(
                ramPackageKey(evictedKey.packageName, evictedKey.userId),
                evictedKey,
            )
        },
    )

    private val inFlightResolutions = HashMap<InFlightCacheToken, Deferred<CachedAppIcon<TBitmap>?>>()

    private var isHydrated: Boolean = false
    private var isPersistenceDegraded: Boolean = false
    private var committedConfig: IconPackPersistedConfig = IconPackPersistedConfig()
    @Volatile
    private var volatileThemedMonochromeFallback: Boolean = false
    @Volatile
    private var volatileIconShape: IconShapeSpec = IconShapeSpec.DEFAULT
    @Volatile
    private var volatileLegacyReshapeMode: LegacyIconReshapeMode = LegacyIconReshapeMode.OFF
    private var activeMonochromePalette: MonochromePalette? = null
    private var installedPacks: List<IconPackInfo> = emptyList()
    private var activeFilter: AppFilterDefinition = AppFilterDefinition.EMPTY
    private var searchableDrawables: Set<String> = emptySet()
    private val resolvedAccentsByPackage = LinkedHashMap<String, Int>()
    private val resolvedAccentsByApp = LinkedHashMap<AppProfileKey, Int>()
    private var globalGeneration: Long = 0L
    private val packageEpochs = HashMap<AppProfileKey, Long>()
    private val knownUserIdsByPackage = HashMap<String, MutableSet<Int>>()
    private var lastObservedCalendarTag: String = calendarDayProvider.currentCalendarTag()
    private var snapshotGeneration: Long = 0L

    fun currentCalendarTag(): String = calendarDayProvider.currentCalendarTag()

    /**
     * Strictly O(1), zero-I/O, non-blocking RAM lookup safe for 120 Hz UI rendering.
     * Evicts and rejects stale `<calendar>` entries immediately after midnight rollover.
     */
    fun peekMemoryIcon(
        packageName: String,
        activityName: String? = null,
        userId: Int = AppProfileKey.PERSONAL_USER_ID,
    ): CachedAppIcon<TBitmap>? {
        if (userId < 0) return null
        val pkg = packageName.trim()
        if (pkg.isEmpty()) return null

        val normAct = ComponentInfoParser.normalizeComponentOrNull(pkg, activityName)?.className
        val candidateKey = if (normAct != null) {
            latestRamKeyByComponent[ramComponentKey(pkg, normAct, userId)]
                ?: latestRamKeyByPackage[ramPackageKey(pkg, userId)]
        } else {
            latestRamKeyByPackage[ramPackageKey(pkg, userId)]
        } ?: return null

        if (candidateKey.calendarTag != IconCacheKey.STATIC_CALENDAR_TAG &&
            candidateKey.calendarTag != calendarDayProvider.currentCalendarTag()
        ) {
            memoryCache.remove(candidateKey)
            return null
        }

        val keyMonoToken = IconCacheKey.extractMonochromeToken(candidateKey.packIdentity)
        if (volatileThemedMonochromeFallback) {
            val currentToken = safeResolveMonochromePalette().cacheToken
            if (keyMonoToken != currentToken) {
                memoryCache.remove(candidateKey)
                return null
            }
        } else if (keyMonoToken != null) {
            memoryCache.remove(candidateKey)
            return null
        }

        if (IconCacheKey.extractShapeToken(candidateKey.packIdentity) != volatileIconShape.cacheToken ||
            IconCacheKey.extractLegacyModeToken(candidateKey.packIdentity) != volatileLegacyReshapeMode.name
        ) {
            memoryCache.remove(candidateKey)
            return null
        }

        val hit = memoryCache.get(candidateKey) ?: return null
        return hit.copy(cacheTier = CacheHitTier.RAM_HIT)
    }

    suspend fun hydrate(): IconPackRuntimeSnapshot = withContext(ioDispatcher) {
        recordIoThreadCheck()
        stateMutex.withLock {
            ensureHydratedLocked()
            mutableState.value
        }
    }

    suspend fun refreshSystemThemePalette(): IconPackRuntimeSnapshot = withContext(ioDispatcher) {
        recordIoThreadCheck()
        stateMutex.withLock {
            if (!isHydrated) {
                ensureHydratedLocked()
                return@withLock mutableState.value
            }

            val nextPalette = if (committedConfig.themedMonochromeFallback) {
                safeResolveMonochromePalette()
            } else {
                null
            }
            if (nextPalette != activeMonochromePalette) {
                activeMonochromePalette = nextPalette
                invalidateGlobalLocked()
                publishSnapshotLocked()
            }
            mutableState.value
        }
    }

    suspend fun refreshInstalledPacks(): IconPackRuntimeSnapshot = withContext(ioDispatcher) {
        recordIoThreadCheck()
        stateMutex.withLock {
            if (!isHydrated) {
                ensureHydratedLocked()
                return@withLock mutableState.value
            }

            val previousPacksByPkg = installedPacks.associateBy { it.packageName }
            val currentPacks = discoverInstalledPacksFiltered()
            val currentPacksByPkg = currentPacks.associateBy { it.packageName }
            val removedPacks = previousPacksByPkg.keys - currentPacksByPkg.keys

            var nextConfig = committedConfig
            var globalInvalidated = false

            val currentActive = nextConfig.activePackPackageName
            if (currentActive != null && currentActive !in currentPacksByPkg) {
                nextConfig = nextConfig.copy(activePackPackageName = null)
                activeFilter = AppFilterDefinition.EMPTY
                searchableDrawables = emptySet()
                globalInvalidated = true
            }

            if (removedPacks.isNotEmpty() && nextConfig.overrides.isNotEmpty()) {
                val prunedOverrides = nextConfig.overrides.filterValues { override ->
                    override !is AppIconOverride.CustomPackDrawable ||
                        override.packPackageName !in removedPacks
                }
                if (prunedOverrides.size != nextConfig.overrides.size) {
                    nextConfig = nextConfig.copy(overrides = prunedOverrides)
                }
            }

            val survivingActive = nextConfig.activePackPackageName
            if (survivingActive != null) {
                val prevInfo = previousPacksByPkg[survivingActive]
                val currInfo = currentPacksByPkg[survivingActive]
                if (prevInfo == null ||
                    currInfo == null ||
                    prevInfo.versionCode != currInfo.versionCode ||
                    activeFilter === AppFilterDefinition.EMPTY
                ) {
                    activeFilter = safeLoadAppFilter(survivingActive)
                    searchableDrawables = safeLoadSearchableDrawables(survivingActive, activeFilter)
                    globalInvalidated = true
                }
            }

            installedPacks = currentPacks
            if (nextConfig != committedConfig) {
                try {
                    persistence.writeConfig(nextConfig)
                    committedConfig = nextConfig
                    isPersistenceDegraded = false
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    onErrorLogger("Failed persisting offline icon pack reconciliation", e)
                    committedConfig = nextConfig
                    isPersistenceDegraded = true
                }
            }

            val nextPalette = if (nextConfig.themedMonochromeFallback) {
                safeResolveMonochromePalette()
            } else {
                null
            }
            val paletteChanged = nextPalette != activeMonochromePalette
            if (paletteChanged) {
                activeMonochromePalette = nextPalette
            }

            if (globalInvalidated || paletteChanged) {
                invalidateGlobalLocked()
                if (globalInvalidated) {
                    diskCache.invalidateAll()
                }
            }

            publishSnapshotLocked()
            mutableState.value
        }
    }

    suspend fun setActiveIconPack(packPackageName: String?): IconPackMutationResult {
        val normalizedPack = if (packPackageName != null) {
            val trimmed = packPackageName.trim()
            if (trimmed.isEmpty()) {
                return IconPackMutationResult.ValidationRejected("blank_pack_package_name")
            }
            if (trimmed == ownPackageName) {
                return IconPackMutationResult.ValidationRejected("own_package_not_allowed")
            }
            trimmed
        } else {
            null
        }

        return withContext(ioDispatcher) {
            recordIoThreadCheck()
            stateMutex.withLock {
                if (!ensureHydratedLocked()) {
                    return@withLock IconPackMutationResult.PersistenceFailed("hydration_read_failed")
                }

                if (normalizedPack != null) {
                    installedPacks = discoverInstalledPacksFiltered()
                    if (installedPacks.none { it.packageName == normalizedPack }) {
                        return@withLock IconPackMutationResult.ValidationRejected("icon_pack_not_installed")
                    }
                }

                val candidate = committedConfig.copy(activePackPackageName = normalizedPack)
                if (candidate == committedConfig && !isPersistenceDegraded) {
                    publishSnapshotLocked()
                    return@withLock IconPackMutationResult.Committed
                }

                try {
                    persistence.writeConfig(candidate)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    onErrorLogger("Failed persisting active icon pack selection", e)
                    return@withLock IconPackMutationResult.PersistenceFailed(
                        e.message ?: e.javaClass.simpleName,
                    )
                }

                committedConfig = candidate
                isPersistenceDegraded = false
                if (normalizedPack != null) {
                    activeFilter = safeLoadAppFilter(normalizedPack)
                    searchableDrawables = safeLoadSearchableDrawables(normalizedPack, activeFilter)
                } else {
                    activeFilter = AppFilterDefinition.EMPTY
                    searchableDrawables = emptySet()
                }
                invalidateGlobalLocked()
                diskCache.invalidateAll()
                publishSnapshotLocked()
                IconPackMutationResult.Committed
            }
        }
    }

    suspend fun setThemedMonochromeFallback(enabled: Boolean): IconPackMutationResult =
        withContext(ioDispatcher) {
            recordIoThreadCheck()
            stateMutex.withLock {
                if (!ensureHydratedLocked()) {
                    return@withLock IconPackMutationResult.PersistenceFailed("hydration_read_failed")
                }

                val nextPalette = if (enabled) safeResolveMonochromePalette() else null
                val candidate = committedConfig.copy(themedMonochromeFallback = enabled)
                if (candidate == committedConfig && !isPersistenceDegraded) {
                    if (nextPalette != activeMonochromePalette) {
                        activeMonochromePalette = nextPalette
                        invalidateGlobalLocked()
                    }
                    publishSnapshotLocked()
                    return@withLock IconPackMutationResult.Committed
                }

                try {
                    persistence.writeConfig(candidate)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    onErrorLogger("Failed persisting themed monochrome toggle", e)
                    return@withLock IconPackMutationResult.PersistenceFailed(
                        e.message ?: e.javaClass.simpleName,
                    )
                }

                committedConfig = candidate
                volatileThemedMonochromeFallback = enabled
                activeMonochromePalette = nextPalette
                isPersistenceDegraded = false
                invalidateGlobalLocked()
                publishSnapshotLocked()
                IconPackMutationResult.Committed
            }
        }

    suspend fun setIconShape(iconShape: IconShapeSpec): IconPackMutationResult =
        withContext(ioDispatcher) {
            recordIoThreadCheck()
            stateMutex.withLock {
                if (!ensureHydratedLocked()) {
                    return@withLock IconPackMutationResult.PersistenceFailed("hydration_read_failed")
                }

                val candidate = committedConfig.copy(iconShape = iconShape)
                if (candidate == committedConfig && !isPersistenceDegraded) {
                    publishSnapshotLocked()
                    return@withLock IconPackMutationResult.Committed
                }

                try {
                    persistence.writeConfig(candidate)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    onErrorLogger("Failed persisting icon shape", e)
                    return@withLock IconPackMutationResult.PersistenceFailed(
                        e.message ?: e.javaClass.simpleName,
                    )
                }

                committedConfig = candidate
                volatileIconShape = iconShape
                isPersistenceDegraded = false
                invalidateGlobalLocked()
                try {
                    diskCache.invalidateAll()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    onErrorLogger("Failed invalidating icon disk cache after shape change", e)
                }
                publishSnapshotLocked()
                IconPackMutationResult.Committed
            }
        }

    suspend fun setLegacyReshapeMode(mode: LegacyIconReshapeMode): IconPackMutationResult =
        withContext(ioDispatcher) {
            recordIoThreadCheck()
            stateMutex.withLock {
                if (!ensureHydratedLocked()) {
                    return@withLock IconPackMutationResult.PersistenceFailed("hydration_read_failed")
                }

                val candidate = committedConfig.copy(legacyReshapeMode = mode)
                if (candidate == committedConfig && !isPersistenceDegraded) {
                    publishSnapshotLocked()
                    return@withLock IconPackMutationResult.Committed
                }

                try {
                    persistence.writeConfig(candidate)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    onErrorLogger("Failed persisting legacy icon reshape mode", e)
                    return@withLock IconPackMutationResult.PersistenceFailed(
                        e.message ?: e.javaClass.simpleName,
                    )
                }

                committedConfig = candidate
                volatileLegacyReshapeMode = mode
                isPersistenceDegraded = false
                invalidateGlobalLocked()
                try {
                    diskCache.invalidateAll()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    onErrorLogger("Failed invalidating icon disk cache after legacy mode change", e)
                }
                publishSnapshotLocked()
                IconPackMutationResult.Committed
            }
        }

    suspend fun setAppOverride(
        component: NormalizedComponent,
        override: AppIconOverride,
    ): IconPackMutationResult {
        val sanitizedOverride = when (override) {
            is AppIconOverride.ForceSystemDefault -> AppIconOverride.ForceSystemDefault
            is AppIconOverride.CustomPackDrawable -> {
                val packPkg = override.packPackageName.trim()
                val drawable = ComponentInfoParser.normalizeDrawableIdentifier(override.drawableName)
                    ?: return IconPackMutationResult.ValidationRejected("invalid_drawable_identifier")
                if (packPkg.isEmpty()) {
                    return IconPackMutationResult.ValidationRejected("blank_pack_package_name")
                }
                AppIconOverride.CustomPackDrawable(packPkg, drawable)
            }
        }

        return withContext(ioDispatcher) {
            recordIoThreadCheck()
            stateMutex.withLock {
                if (!ensureHydratedLocked()) {
                    return@withLock IconPackMutationResult.PersistenceFailed("hydration_read_failed")
                }

                if (sanitizedOverride is AppIconOverride.CustomPackDrawable) {
                    val activePack = committedConfig.activePackPackageName
                    if (activePack == null || activePack != sanitizedOverride.packPackageName) {
                        return@withLock IconPackMutationResult.ValidationRejected(
                            "override_pack_mismatch_with_active_pack",
                        )
                    }
                    val existsInPack = try {
                        packGateway.hasPackDrawable(activePack, sanitizedOverride.drawableName)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        onErrorLogger("Failed checking override drawable existence", e)
                        false
                    }
                    if (!existsInPack) {
                        return@withLock IconPackMutationResult.ValidationRejected(
                            "override_drawable_not_found",
                        )
                    }
                }

                val nextOverrides = LinkedHashMap(committedConfig.overrides)
                nextOverrides[component] = sanitizedOverride
                val candidate = committedConfig.copy(overrides = nextOverrides)
                if (candidate == committedConfig && !isPersistenceDegraded) {
                    publishSnapshotLocked()
                    return@withLock IconPackMutationResult.Committed
                }

                try {
                    persistence.writeConfig(candidate)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    onErrorLogger("Failed persisting app icon override", e)
                    return@withLock IconPackMutationResult.PersistenceFailed(
                        e.message ?: e.javaClass.simpleName,
                    )
                }

                committedConfig = candidate
                isPersistenceDegraded = false
                val invalidatedProfiles = invalidateAllProfilesForPackageLocked(component.packageName)
                for (uid in invalidatedProfiles) {
                    diskCache.invalidateByPackagePrefix(component.packageName, uid)
                }
                publishSnapshotLocked()
                IconPackMutationResult.Committed
            }
        }
    }

    suspend fun clearAppOverride(component: NormalizedComponent): IconPackMutationResult =
        withContext(ioDispatcher) {
            recordIoThreadCheck()
            stateMutex.withLock {
                if (!ensureHydratedLocked()) {
                    return@withLock IconPackMutationResult.PersistenceFailed("hydration_read_failed")
                }
                if (component !in committedConfig.overrides && !isPersistenceDegraded) {
                    return@withLock IconPackMutationResult.Committed
                }

                val nextOverrides = LinkedHashMap(committedConfig.overrides)
                nextOverrides.remove(component)
                val candidate = committedConfig.copy(overrides = nextOverrides)

                try {
                    persistence.writeConfig(candidate)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    onErrorLogger("Failed persisting clearAppOverride", e)
                    return@withLock IconPackMutationResult.PersistenceFailed(
                        e.message ?: e.javaClass.simpleName,
                    )
                }

                committedConfig = candidate
                isPersistenceDegraded = false
                val invalidatedProfiles = invalidateAllProfilesForPackageLocked(component.packageName)
                for (uid in invalidatedProfiles) {
                    diskCache.invalidateByPackagePrefix(component.packageName, uid)
                }
                publishSnapshotLocked()
                IconPackMutationResult.Committed
            }
        }

    suspend fun clearAllOverrides(): IconPackMutationResult =
        withContext(ioDispatcher) {
            recordIoThreadCheck()
            stateMutex.withLock {
                if (!ensureHydratedLocked()) {
                    return@withLock IconPackMutationResult.PersistenceFailed("hydration_read_failed")
                }
                if (committedConfig.overrides.isEmpty() && !isPersistenceDegraded) {
                    return@withLock IconPackMutationResult.Committed
                }

                val candidate = committedConfig.copy(overrides = emptyMap())
                try {
                    persistence.writeConfig(candidate)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    onErrorLogger("Failed persisting clearAllOverrides", e)
                    return@withLock IconPackMutationResult.PersistenceFailed(
                        e.message ?: e.javaClass.simpleName,
                    )
                }

                committedConfig = candidate
                isPersistenceDegraded = false
                invalidateGlobalLocked()
                diskCache.invalidateAll()
                publishSnapshotLocked()
                IconPackMutationResult.Committed
            }
        }

    suspend fun evictMemoryCacheOnly() {
        withContext(ioDispatcher) {
            recordIoThreadCheck()
            stateMutex.withLock {
                invalidateGlobalLocked()
                publishSnapshotLocked()
            }
        }
    }

    suspend fun clearCaches() {
        withContext(ioDispatcher) {
            recordIoThreadCheck()
            stateMutex.withLock {
                invalidateGlobalLocked()
                diskCache.invalidateAll()
                publishSnapshotLocked()
            }
        }
    }

    suspend fun searchActivePackDrawables(
        query: String,
        limit: Int = DEFAULT_SEARCH_LIMIT,
    ): List<String> {
        val safeLimit = limit.coerceAtLeast(1)
        val trimmedQuery = asciiLowercase(query.trim())
        return withContext(ioDispatcher) {
            recordIoThreadCheck()
            val allDrawables = stateMutex.withLock {
                ensureHydratedLocked()
                searchableDrawables
            }
            if (allDrawables.isEmpty()) return@withContext emptyList()
            if (trimmedQuery.isEmpty()) {
                return@withContext allDrawables.asSequence()
                    .sorted()
                    .take(safeLimit)
                    .toList()
            }

            val prefixMatches = ArrayList<String>()
            val substringMatches = ArrayList<String>()
            for (name in allDrawables) {
                val lower = asciiLowercase(name)
                if (lower.startsWith(trimmedQuery)) {
                    prefixMatches += name
                } else if (lower.contains(trimmedQuery)) {
                    substringMatches += name
                }
            }
            prefixMatches.sort()
            substringMatches.sort()
            val combined = ArrayList<String>(minOf(safeLimit, prefixMatches.size + substringMatches.size))
            for (item in prefixMatches) {
                combined += item
                if (combined.size >= safeLimit) return@withContext java.util.List.copyOf(combined)
            }
            for (item in substringMatches) {
                combined += item
                if (combined.size >= safeLimit) break
            }
            java.util.List.copyOf(combined)
        }
    }

    suspend fun loadActivePackDrawablePreview(drawableName: String): TBitmap? {
        val normalized = ComponentInfoParser.normalizeDrawableIdentifier(drawableName) ?: return null
        return withContext(ioDispatcher) {
            recordIoThreadCheck()
            val activePack = stateMutex.withLock {
                ensureHydratedLocked()
                committedConfig.activePackPackageName
            } ?: return@withContext null
            safeLoadPackDrawable(activePack, normalized)?.bitmap
        }
    }

    suspend fun resolveAppIcon(
        packageName: String,
        activityName: String? = null,
        userId: Int = AppProfileKey.PERSONAL_USER_ID,
    ): CachedAppIcon<TBitmap>? {
        if (userId < 0) return null
        val pkg = packageName.trim()
        if (pkg.isEmpty() ||
            pkg.contains('@') ||
            pkg.any(Char::isWhitespace) ||
            pkg == ownPackageName ||
            pkg in safeHomePackages()
        ) {
            return null
        }
        val appKey = AppProfileKey(pkg, userId)
        val normComponent = ComponentInfoParser.normalizeComponentOrNull(pkg, activityName)
        val normActivity = normComponent?.className.orEmpty()

        return withContext(ioDispatcher) {
            recordIoThreadCheck()
            val appVersionCode = safeGetInstalledAppVersionCode(pkg) ?: 0L

            var sweepTagToRun: String? = null
            var immediateHit: CachedAppIcon<TBitmap>? = null
            lateinit var deferredToAwait: Deferred<CachedAppIcon<TBitmap>?>

            stateMutex.withLock {
                ensureHydratedLocked()
                recordKnownUserIdLocked(pkg, userId)

                val todayTag = calendarDayProvider.currentCalendarTag()
                if (todayTag != lastObservedCalendarTag) {
                    lastObservedCalendarTag = todayTag
                    handleCalendarRolloverLocked(todayTag)
                    sweepTagToRun = todayTag
                }

                val activePack = committedConfig.activePackPackageName
                val activePackVer = activePack?.let { packPkg ->
                    installedPacks.firstOrNull { it.packageName == packPkg }?.versionCode
                        ?: safeGetPackVersionCode(packPkg)
                        ?: 0L
                }
                val rawOverride = findRawOverrideLocked(pkg, normComponent)
                val effectiveOverride = when (rawOverride) {
                    null -> null
                    AppIconOverride.ForceSystemDefault -> AppIconOverride.ForceSystemDefault
                    is AppIconOverride.CustomPackDrawable -> {
                        if (activePack != null && rawOverride.packPackageName == activePack) {
                            rawOverride
                        } else {
                            null
                        }
                    }
                }
                val calendarRule = if (activePack != null &&
                    effectiveOverride !is AppIconOverride.ForceSystemDefault
                ) {
                    activeFilter.matchesCalendar(pkg, normActivity.ifEmpty { null })
                } else {
                    null
                }

                val calendarTag = if (calendarRule != null) todayTag else IconCacheKey.STATIC_CALENDAR_TAG
                val mono = committedConfig.themedMonochromeFallback
                val capturedPalette = if (mono) safeResolveMonochromePalette() else null
                val capturedIconShape = committedConfig.iconShape
                val capturedLegacyReshapeMode = committedConfig.legacyReshapeMode
                if (capturedPalette != activeMonochromePalette) {
                    activeMonochromePalette = capturedPalette
                    invalidateGlobalLocked()
                    publishSnapshotLocked()
                }
                val packIdentity = IconCacheKey.buildPackIdentity(
                    activePackPackageName = activePack,
                    activePackVersionCode = activePackVer,
                    scaleFactorRawBits = activeFilter.scaleFactor.toRawBits(),
                    forceSystemOverride = effectiveOverride is AppIconOverride.ForceSystemDefault,
                    themedMonochromeFallback = mono,
                    monochromePalette = capturedPalette,
                    iconShape = capturedIconShape,
                    legacyReshapeMode = capturedLegacyReshapeMode,
                )
                val overrideIdentity = IconCacheKey.overrideIdentityFor(effectiveOverride, activePack)

                val cacheKey = IconCacheKey(
                    packageName = pkg,
                    activityName = normActivity,
                    targetAppVersionCode = appVersionCode,
                    packIdentity = packIdentity,
                    overrideIdentity = overrideIdentity,
                    calendarTag = calendarTag,
                    targetSizePx = targetIconSizePx,
                    userId = userId,
                )

                val ramHit = memoryCache.get(cacheKey)
                if (ramHit != null) {
                    syncRamIndexesLocked(cacheKey)
                    if (recordResolvedAccentLocked(appKey, ramHit.accentColorArgb)) {
                        publishSnapshotLocked()
                    }
                    immediateHit = ramHit.copy(cacheTier = CacheHitTier.RAM_HIT)
                    return@withLock
                }

                val capturedGlobalGen = globalGeneration
                val capturedPkgEpoch = packageEpochLocked(appKey)
                val token = InFlightCacheToken(
                    cacheKey = cacheKey,
                    globalGeneration = capturedGlobalGen,
                    packageEpoch = capturedPkgEpoch,
                )
                val existing = inFlightResolutions[token]
                if (existing != null) {
                    deferredToAwait = existing
                } else {
                    val capturedFilter = activeFilter
                    var created: Deferred<CachedAppIcon<TBitmap>?>? = null
                    created = repositoryScope.async(ioDispatcher, start = CoroutineStart.LAZY) {
                        try {
                            resolveDiskOrCold(
                                token = token,
                                appKey = appKey,
                                normActivity = normActivity.ifEmpty { null },
                                activePack = activePack,
                                capturedFilter = capturedFilter,
                                effectiveOverride = effectiveOverride,
                                themedMonochrome = mono,
                                capturedMonochromePalette = capturedPalette,
                                calendarRule = calendarRule,
                                capturedIconShape = capturedIconShape,
                                capturedLegacyReshapeMode = capturedLegacyReshapeMode,
                            )
                        } finally {
                            withContext(NonCancellable) {
                                stateMutex.withLock {
                                    if (inFlightResolutions[token] === created) {
                                        inFlightResolutions.remove(token)
                                    }
                                }
                            }
                        }
                    }
                    inFlightResolutions[token] = created
                    deferredToAwait = created
                }
            }

            sweepTagToRun?.let { diskCache.sweepStaleCalendarEntries(it) }
            immediateHit ?: deferredToAwait.await()
        }
    }

    suspend fun prewarmPackages(requests: Collection<IconResolveRequest>) {
        if (requests.isEmpty()) return
        val homePkgs = safeHomePackages()
        val unique = LinkedHashSet<IconResolveRequest>(requests.size)
        for (req in requests) {
            val pkg = req.packageName.trim()
            if (pkg.isEmpty() ||
                pkg.contains('@') ||
                pkg.any(Char::isWhitespace) ||
                pkg == ownPackageName ||
                pkg in homePkgs
            ) {
                continue
            }
            val normAct = ComponentInfoParser.normalizeComponentOrNull(pkg, req.activityName)?.className
            unique += IconResolveRequest(pkg, normAct, req.userId)
        }
        if (unique.isEmpty()) return

        withContext(ioDispatcher) {
            recordIoThreadCheck()
            val semaphore = Semaphore(MAX_PREWARM_CONCURRENCY)
            coroutineScope {
                unique.map { req ->
                    async {
                        semaphore.withPermit {
                            try {
                                resolveAppIcon(req.packageName, req.activityName, req.userId)
                            } catch (e: CancellationException) {
                                throw e
                            } catch (e: Exception) {
                                onErrorLogger("Prewarm failed for ${req.packageName}@u${req.userId}", e)
                            }
                        }
                    }
                }.awaitAll()
            }
        }
    }

    suspend fun onPackageRemoved(
        packageName: String,
        userId: Int = AppProfileKey.PERSONAL_USER_ID,
        retainOverrides: Boolean = false,
    ) {
        onPackagesUnavailable(
            packageNames = listOf(packageName),
            replacing = false,
            userId = userId,
            retainOverrides = retainOverrides,
        )
    }

    suspend fun onPackagesUnavailable(
        packageNames: List<String>,
        replacing: Boolean,
        userId: Int = AppProfileKey.PERSONAL_USER_ID,
        retainOverrides: Boolean = false,
    ) {
        if (replacing || userId < 0) return
        val removed = LinkedHashSet<String>(packageNames.size)
        for (raw in packageNames) {
            val trimmed = raw.trim()
            if (trimmed.isNotEmpty() &&
                !trimmed.contains('@') &&
                trimmed.none(Char::isWhitespace) &&
                trimmed != ownPackageName
            ) {
                removed += trimmed
            }
        }
        if (removed.isEmpty()) return

        withContext(ioDispatcher) {
            recordIoThreadCheck()
            stateMutex.withLock {
                val hydrated = ensureHydratedLocked()
                installedPacks = discoverInstalledPacksFiltered()

                var nextConfig = committedConfig
                val activePackRemoved =
                    userId == AppProfileKey.PERSONAL_USER_ID && nextConfig.activePackPackageName in removed
                if (activePackRemoved) {
                    nextConfig = nextConfig.copy(activePackPackageName = null)
                    activeFilter = AppFilterDefinition.EMPTY
                    searchableDrawables = emptySet()
                }

                if (nextConfig.overrides.isNotEmpty()) {
                    val prunedOverrides = nextConfig.overrides.filter { (comp, override) ->
                        val keepByComponent = retainOverrides || comp.packageName !in removed
                        val keepByPack = override !is AppIconOverride.CustomPackDrawable ||
                            override.packPackageName !in removed ||
                            userId != AppProfileKey.PERSONAL_USER_ID
                        keepByComponent && keepByPack
                    }
                    if (prunedOverrides.size != nextConfig.overrides.size) {
                        nextConfig = nextConfig.copy(overrides = prunedOverrides)
                    }
                }

                if (hydrated && nextConfig != committedConfig) {
                    try {
                        persistence.writeConfig(nextConfig)
                        committedConfig = nextConfig
                        isPersistenceDegraded = false
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        onErrorLogger("Failed persisting uninstall cleanup for icon packs", e)
                        committedConfig = nextConfig
                        isPersistenceDegraded = true
                    }
                } else {
                    committedConfig = nextConfig
                }

                if (activePackRemoved) {
                    invalidateGlobalLocked()
                    diskCache.invalidateAll()
                } else {
                    for (pkg in removed) {
                        invalidateAppProfileLocked(pkg, userId)
                        diskCache.invalidateByPackagePrefix(pkg, userId)
                    }
                }
                publishSnapshotLocked()
            }
        }
    }

    suspend fun onPackageAdded(
        packageName: String,
        userId: Int = AppProfileKey.PERSONAL_USER_ID,
    ) {
        handlePackageAvailableOrChanged(listOf(packageName), userId)
    }

    suspend fun onPackageChanged(
        packageName: String,
        userId: Int = AppProfileKey.PERSONAL_USER_ID,
    ) {
        handlePackageAvailableOrChanged(listOf(packageName), userId)
    }

    suspend fun onPackagesAvailable(
        packageNames: List<String>,
        @Suppress("UNUSED_PARAMETER") replacing: Boolean,
        userId: Int = AppProfileKey.PERSONAL_USER_ID,
    ) {
        handlePackageAvailableOrChanged(packageNames, userId)
    }

    private suspend fun handlePackageAvailableOrChanged(
        packageNames: List<String>,
        userId: Int = AppProfileKey.PERSONAL_USER_ID,
    ) {
        if (userId < 0) return
        val changed = LinkedHashSet<String>(packageNames.size)
        for (raw in packageNames) {
            val trimmed = raw.trim()
            if (trimmed.isNotEmpty() &&
                !trimmed.contains('@') &&
                trimmed.none(Char::isWhitespace) &&
                trimmed != ownPackageName
            ) {
                changed += trimmed
            }
        }
        if (changed.isEmpty()) return

        withContext(ioDispatcher) {
            recordIoThreadCheck()
            stateMutex.withLock {
                ensureHydratedLocked()
                installedPacks = discoverInstalledPacksFiltered()
                val installedSet = installedPacks.mapTo(HashSet()) { it.packageName }
                val activePack = committedConfig.activePackPackageName

                if (activePack != null && activePack in changed && userId == AppProfileKey.PERSONAL_USER_ID) {
                    if (activePack in installedSet) {
                        activeFilter = safeLoadAppFilter(activePack)
                        searchableDrawables = safeLoadSearchableDrawables(activePack, activeFilter)
                    } else {
                        val pruned = committedConfig.overrides.filterValues { ovr ->
                            ovr !is AppIconOverride.CustomPackDrawable || ovr.packPackageName != activePack
                        }
                        val nextConfig = committedConfig.copy(
                            activePackPackageName = null,
                            overrides = pruned,
                        )
                        try {
                            persistence.writeConfig(nextConfig)
                            committedConfig = nextConfig
                            isPersistenceDegraded = false
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            onErrorLogger("Failed persisting missing pack cleanup", e)
                            committedConfig = nextConfig
                            isPersistenceDegraded = true
                        }
                        activeFilter = AppFilterDefinition.EMPTY
                        searchableDrawables = emptySet()
                    }
                    invalidateGlobalLocked()
                    diskCache.invalidateAll()
                } else {
                    for (pkg in changed) {
                        recordKnownUserIdLocked(pkg, userId)
                        invalidateAppProfileLocked(pkg, userId)
                        diskCache.invalidateByPackagePrefix(pkg, userId)
                    }
                }
                publishSnapshotLocked()
            }
        }
    }

    private suspend fun resolveDiskOrCold(
        token: InFlightCacheToken,
        appKey: AppProfileKey,
        normActivity: String?,
        activePack: String?,
        capturedFilter: AppFilterDefinition,
        effectiveOverride: AppIconOverride?,
        themedMonochrome: Boolean,
        capturedMonochromePalette: MonochromePalette?,
        calendarRule: CalendarIconRule?,
        capturedIconShape: IconShapeSpec,
        capturedLegacyReshapeMode: LegacyIconReshapeMode,
    ): CachedAppIcon<TBitmap>? {
        val capturedKey = token.cacheKey
        val pkg = appKey.packageName

        // Level 2: Disk cache lookup outside stateMutex
        val diskHit = try {
            diskCache.read(capturedKey)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            onErrorLogger("Disk cache read failed for ${appKey.toDiagnosticToken()}", e)
            null
        }

        if (diskHit != null) {
            stateMutex.withLock {
                val stillValid = globalGeneration == token.globalGeneration &&
                    packageEpochLocked(appKey) == token.packageEpoch
                if (stillValid) {
                    putMemoryCacheLocked(capturedKey, diskHit)
                    recordResolvedAccentLocked(appKey, diskHit.accentColorArgb)
                    publishSnapshotLocked()
                }
            }
            return diskHit.copy(cacheTier = CacheHitTier.DISK_HIT)
        }

        // Level 3: Cold decode / PorterDuff composition / badging / 2A accent extraction outside stateMutex
        val coldRaw = computeColdRawBitmap(
            pkg = pkg,
            userId = appKey.userId,
            normActivity = normActivity,
            activePack = activePack,
            capturedFilter = capturedFilter,
            effectiveOverride = effectiveOverride,
            themedMonochrome = themedMonochrome,
            capturedMonochromePalette = capturedMonochromePalette,
            calendarRule = calendarRule,
            capturedIconShape = capturedIconShape,
            capturedLegacyReshapeMode = capturedLegacyReshapeMode,
        ) ?: return null

        val accentColorArgb = withContext(computeDispatcher) {
            IconAccentExtractor.extractAccentColorArgb(
                widthPx = coldRaw.raw.widthPx,
                heightPx = coldRaw.raw.heightPx,
                argbPixels = coldRaw.raw.argbPixels,
                fallbackKey = pkg,
            )
        }

        val coldEntry = CachedAppIcon(
            bitmap = coldRaw.raw.bitmap,
            accentColorArgb = accentColorArgb,
            resolutionOrigin = coldRaw.origin,
            cacheTier = CacheHitTier.COLD_COMPUTED,
            overrideFallbackActive = coldRaw.overrideFallbackActive,
            widthPx = coldRaw.raw.widthPx,
            heightPx = coldRaw.raw.heightPx,
        )

        val preWriteStillValid = stateMutex.withLock {
            globalGeneration == token.globalGeneration &&
                packageEpochLocked(appKey) == token.packageEpoch
        }
        if (!preWriteStillValid) {
            return coldEntry
        }

        val wroteDisk = try {
            diskCache.write(capturedKey, coldEntry)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            onErrorLogger("Disk cache write failed for ${appKey.toDiagnosticToken()}", e)
            false
        }

        var shouldDeleteStaleDisk = false
        stateMutex.withLock {
            val stillValid = globalGeneration == token.globalGeneration &&
                packageEpochLocked(appKey) == token.packageEpoch
            if (stillValid) {
                putMemoryCacheLocked(capturedKey, coldEntry)
                recordResolvedAccentLocked(appKey, accentColorArgb)
                publishSnapshotLocked()
            } else if (wroteDisk) {
                val activeSameKey = memoryCache.containsKey(capturedKey) ||
                    inFlightResolutions.keys.any { other ->
                        other !== token &&
                            other.cacheKey == capturedKey &&
                            other.globalGeneration == globalGeneration &&
                            other.packageEpoch == packageEpochLocked(appKey)
                    }
                shouldDeleteStaleDisk = !activeSameKey
            }
        }
        if (shouldDeleteStaleDisk) {
            diskCache.remove(capturedKey)
        }
        return coldEntry
    }

    private suspend fun computeColdRawBitmap(
        pkg: String,
        userId: Int,
        normActivity: String?,
        activePack: String?,
        capturedFilter: AppFilterDefinition,
        effectiveOverride: AppIconOverride?,
        themedMonochrome: Boolean,
        capturedMonochromePalette: MonochromePalette?,
        calendarRule: CalendarIconRule?,
        capturedIconShape: IconShapeSpec,
        capturedLegacyReshapeMode: LegacyIconReshapeMode,
    ): ColdRawResolution<TBitmap>? {
        var overrideFallbackActive = false

        when (effectiveOverride) {
            AppIconOverride.ForceSystemDefault -> {
                val sysRaw = safeLoadSystemIcon(
                    packageName = pkg,
                    activityName = normActivity,
                    preferMonochrome = themedMonochrome,
                    monochromePalette = capturedMonochromePalette,
                    userId = userId,
                    iconShape = capturedIconShape,
                    legacyReshapeMode = capturedLegacyReshapeMode,
                    applyIconShape = true,
                    applyUserBadge = true,
                ) ?: return null
                return ColdRawResolution(
                    raw = sysRaw,
                    origin = IconResolutionOrigin.OVERRIDE_SYSTEM,
                    overrideFallbackActive = false,
                )
            }

            is AppIconOverride.CustomPackDrawable -> {
                val ovrRaw = safeLoadPackDrawable(
                    packPackageName = effectiveOverride.packPackageName,
                    drawableName = effectiveOverride.drawableName,
                    iconShape = capturedIconShape,
                    legacyReshapeMode = capturedLegacyReshapeMode,
                )
                if (ovrRaw != null) {
                    return ColdRawResolution(
                        raw = safeApplyUserBadgeIfNeeded(ovrRaw, userId),
                        origin = IconResolutionOrigin.OVERRIDE_PACK_DRAWABLE,
                        overrideFallbackActive = false,
                    )
                }
                overrideFallbackActive = true
            }

            null -> Unit
        }

        if (activePack != null) {
            if (calendarRule != null) {
                val day = calendarDayProvider.currentDayOfMonth().coerceIn(1, 31)
                val calRaw = safeLoadPackDrawable(
                    packPackageName = activePack,
                    drawableName = "${calendarRule.prefix}$day",
                    iconShape = capturedIconShape,
                    legacyReshapeMode = capturedLegacyReshapeMode,
                ) ?: if (day in 1..9) {
                    safeLoadPackDrawable(
                        packPackageName = activePack,
                        drawableName = "${calendarRule.prefix}0$day",
                        iconShape = capturedIconShape,
                        legacyReshapeMode = capturedLegacyReshapeMode,
                    )
                } else {
                    null
                }
                if (calRaw != null) {
                    return ColdRawResolution(
                        raw = safeApplyUserBadgeIfNeeded(calRaw, userId),
                        origin = IconResolutionOrigin.PACK_CALENDAR,
                        overrideFallbackActive = overrideFallbackActive,
                    )
                }
            }

            val dedicatedName = capturedFilter.resolveDedicatedDrawable(pkg, normActivity)
            if (dedicatedName != null) {
                val dedicatedRaw = safeLoadPackDrawable(
                    packPackageName = activePack,
                    drawableName = dedicatedName,
                    iconShape = capturedIconShape,
                    legacyReshapeMode = capturedLegacyReshapeMode,
                )
                if (dedicatedRaw != null) {
                    return ColdRawResolution(
                        raw = safeApplyUserBadgeIfNeeded(dedicatedRaw, userId),
                        origin = IconResolutionOrigin.PACK_DEDICATED,
                        overrideFallbackActive = overrideFallbackActive,
                    )
                }
            }

            if (capturedFilter.hasCompositionLayers) {
                val baseIcon = safeLoadSystemIcon(
                    packageName = pkg,
                    activityName = normActivity,
                    preferMonochrome = themedMonochrome,
                    monochromePalette = capturedMonochromePalette,
                    userId = userId,
                    iconShape = capturedIconShape,
                    legacyReshapeMode = capturedLegacyReshapeMode,
                    applyIconShape = false,
                    applyUserBadge = false,
                )
                if (baseIcon != null) {
                    val backName = IconCompositionPlanner.selectDeterministic(capturedFilter.iconBacks, pkg)
                    val maskName = IconCompositionPlanner.selectDeterministic(capturedFilter.iconMasks, pkg)
                    val uponName = IconCompositionPlanner.selectDeterministic(capturedFilter.iconUpons, pkg)

                    val iconBack = backName?.let { safeLoadPackDrawable(activePack, it) }
                    val iconMask = maskName?.let { safeLoadPackDrawable(activePack, it) }
                    val iconUpon = uponName?.let { safeLoadPackDrawable(activePack, it) }

                    if (iconBack != null || iconMask != null || iconUpon != null) {
                        val blendOp = if (iconMask != null) {
                            MaskPolarityDetector.detect(
                                widthPx = iconMask.widthPx,
                                heightPx = iconMask.heightPx,
                                argbPixels = iconMask.argbPixels,
                            )
                        } else {
                            MaskBlendOp.DST_OUT
                        }
                        val plan = IconCompositionPlanner.plan(
                            packageName = pkg,
                            appFilter = capturedFilter,
                            targetSizePx = targetIconSizePx,
                            baseWidthPx = baseIcon.widthPx,
                            baseHeightPx = baseIcon.heightPx,
                            maskBlendOp = blendOp,
                        )
                        val composed = withContext(computeDispatcher) {
                            iconCompositor.compose(
                                plan = plan,
                                baseIcon = baseIcon,
                                iconBack = iconBack,
                                iconMask = iconMask,
                                iconUpon = iconUpon,
                            )
                        }
                        if (PureJvmArgbIconCompositor.hasVisiblePixels(composed.argbPixels)) {
                            val reshapedComposed = if (capturedLegacyReshapeMode != LegacyIconReshapeMode.OFF) {
                                safeReshapePackComposedIcon(
                                    raw = composed,
                                    iconShape = capturedIconShape,
                                    legacyReshapeMode = capturedLegacyReshapeMode,
                                )
                            } else {
                                composed
                            }
                            return ColdRawResolution(
                                raw = safeApplyUserBadgeIfNeeded(reshapedComposed, userId),
                                origin = IconResolutionOrigin.PACK_MASK_COMPOSED,
                                overrideFallbackActive = overrideFallbackActive,
                            )
                        }
                    }
                }
            }
        }

        val fallbackRaw = safeLoadSystemIcon(
            packageName = pkg,
            activityName = normActivity,
            preferMonochrome = themedMonochrome,
            monochromePalette = capturedMonochromePalette,
            userId = userId,
            iconShape = capturedIconShape,
            legacyReshapeMode = capturedLegacyReshapeMode,
            applyIconShape = true,
            applyUserBadge = true,
        ) ?: return null
        return ColdRawResolution(
            raw = fallbackRaw,
            origin = IconResolutionOrigin.SYSTEM_FALLBACK,
            overrideFallbackActive = overrideFallbackActive,
        )
    }

    private suspend fun ensureHydratedLocked(): Boolean {
        if (isHydrated) return true

        val diskConfig = try {
            persistence.readConfig()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            onErrorLogger("Failed reading IconPack DataStore config", e)
            isPersistenceDegraded = true
            publishSnapshotLocked()
            return false
        }

        val packs = discoverInstalledPacksFiltered()
        val packNames = packs.mapTo(HashSet()) { it.packageName }

        var reconciled = diskConfig
        val activePack = reconciled.activePackPackageName
        if (activePack != null && activePack !in packNames) {
            reconciled = reconciled.copy(activePackPackageName = null)
        }
        if (reconciled.overrides.isNotEmpty()) {
            val validOverrides = reconciled.overrides.filterValues { ovr ->
                ovr !is AppIconOverride.CustomPackDrawable || ovr.packPackageName in packNames
            }
            if (validOverrides.size != reconciled.overrides.size) {
                reconciled = reconciled.copy(overrides = validOverrides)
            }
        }

        installedPacks = packs
        if (reconciled != diskConfig) {
            try {
                persistence.writeConfig(reconciled)
                isPersistenceDegraded = false
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                onErrorLogger("Failed persisting initial icon pack reconciliation", e)
                isPersistenceDegraded = true
            }
        } else {
            isPersistenceDegraded = false
        }

        committedConfig = reconciled
        volatileThemedMonochromeFallback = reconciled.themedMonochromeFallback
        volatileIconShape = reconciled.iconShape
        volatileLegacyReshapeMode = reconciled.legacyReshapeMode
        activeMonochromePalette = if (reconciled.themedMonochromeFallback) {
            safeResolveMonochromePalette()
        } else {
            null
        }
        val survivingActive = reconciled.activePackPackageName
        if (survivingActive != null) {
            activeFilter = safeLoadAppFilter(survivingActive)
            searchableDrawables = safeLoadSearchableDrawables(survivingActive, activeFilter)
        } else {
            activeFilter = AppFilterDefinition.EMPTY
            searchableDrawables = emptySet()
        }
        isHydrated = true
        publishSnapshotLocked()
        return true
    }

    private fun invalidateGlobalLocked() {
        globalGeneration++
        inFlightResolutions.clear()
        resolvedAccentsByPackage.clear()
        resolvedAccentsByApp.clear()
        latestRamKeyByComponent.clear()
        latestRamKeyByPackage.clear()
        memoryCache.clear()
    }

    private fun invalidateAppProfileLocked(
        packageName: String,
        userId: Int,
    ) {
        val appKey = AppProfileKey(packageName, userId)
        packageEpochs[appKey] = (packageEpochs[appKey] ?: 0L) + 1L
        val iter = inFlightResolutions.keys.iterator()
        while (iter.hasNext()) {
            val cacheKey = iter.next().cacheKey
            if (cacheKey.packageName == packageName && cacheKey.userId == userId) {
                iter.remove()
            }
        }
        resolvedAccentsByApp.remove(appKey)
        if (userId == AppProfileKey.PERSONAL_USER_ID) {
            resolvedAccentsByPackage.remove(packageName)
        }
        val pkgPrefix = "$userId:$packageName/"
        val compIter = latestRamKeyByComponent.keys.iterator()
        while (compIter.hasNext()) {
            if (compIter.next().startsWith(pkgPrefix)) {
                compIter.remove()
            }
        }
        latestRamKeyByPackage.remove(ramPackageKey(packageName, userId))
        memoryCache.removeIf { it.packageName == packageName && it.userId == userId }
    }

    private fun invalidateAllProfilesForPackageLocked(packageName: String): Set<Int> {
        val profilesToInvalidate = LinkedHashSet<Int>().apply {
            add(AppProfileKey.PERSONAL_USER_ID)
            knownUserIdsByPackage[packageName]?.let(::addAll)
            memoryCache.snapshotKeys().forEach { cachedKey ->
                if (cachedKey.packageName == packageName) {
                    add(cachedKey.userId)
                }
            }
        }
        for (uid in profilesToInvalidate) {
            invalidateAppProfileLocked(packageName, uid)
        }
        return profilesToInvalidate
    }

    private fun handleCalendarRolloverLocked(newCalendarTag: String) {
        globalGeneration++
        val affectedApps = HashSet<AppProfileKey>()
        memoryCache.removeIf { key ->
            val stale = key.calendarTag != IconCacheKey.STATIC_CALENDAR_TAG &&
                key.calendarTag != newCalendarTag
            if (stale) {
                affectedApps.add(AppProfileKey(key.packageName, key.userId))
            }
            stale
        }
        for (appKey in affectedApps) {
            resolvedAccentsByApp.remove(appKey)
            if (appKey.userId == AppProfileKey.PERSONAL_USER_ID) {
                resolvedAccentsByPackage.remove(appKey.packageName)
            }
            packageEpochs[appKey] = (packageEpochs[appKey] ?: 0L) + 1L
        }
    }

    private fun packageEpochLocked(appKey: AppProfileKey): Long =
        packageEpochs[appKey] ?: 0L

    private fun recordKnownUserIdLocked(
        packageName: String,
        userId: Int,
    ) {
        val set = knownUserIdsByPackage.getOrPut(packageName) { LinkedHashSet() }
        set.add(AppProfileKey.PERSONAL_USER_ID)
        set.add(userId)
    }

    private fun recordResolvedAccentLocked(
        appKey: AppProfileKey,
        accentColorArgb: Int,
    ): Boolean {
        var changed = false
        if (resolvedAccentsByApp[appKey] != accentColorArgb) {
            resolvedAccentsByApp[appKey] = accentColorArgb
            changed = true
        }
        if (appKey.userId == AppProfileKey.PERSONAL_USER_ID &&
            resolvedAccentsByPackage[appKey.packageName] != accentColorArgb
        ) {
            resolvedAccentsByPackage[appKey.packageName] = accentColorArgb
            changed = true
        }
        return changed
    }

    private fun ramComponentKey(
        packageName: String,
        activityName: String,
        userId: Int,
    ): String = "$userId:$packageName/$activityName"

    private fun ramPackageKey(
        packageName: String,
        userId: Int,
    ): String = "$userId:$packageName"

    private fun putMemoryCacheLocked(
        key: IconCacheKey,
        entry: CachedAppIcon<TBitmap>,
    ) {
        memoryCache.put(key, entry)
        syncRamIndexesLocked(key)
    }

    private fun syncRamIndexesLocked(key: IconCacheKey) {
        if (key.activityName.isNotEmpty()) {
            latestRamKeyByComponent[ramComponentKey(key.packageName, key.activityName, key.userId)] = key
        }
        latestRamKeyByPackage[ramPackageKey(key.packageName, key.userId)] = key
    }

    private fun findRawOverrideLocked(
        pkg: String,
        normComponent: NormalizedComponent?,
    ): AppIconOverride? {
        if (normComponent != null) {
            committedConfig.overrides[normComponent]?.let { return it }
        } else {
            committedConfig.overrides.entries.firstOrNull { it.key.packageName == pkg }?.let {
                return it.value
            }
        }
        return null
    }

    private fun publishSnapshotLocked() {
        snapshotGeneration++
        val memStats = memoryCache.snapshotStats()
        val diskStats = diskCache.stats()
        val activePkg = committedConfig.activePackPackageName
        val activeInfo = activePkg?.let { pkg ->
            installedPacks.firstOrNull { it.packageName == pkg }
        }
        val snapshot = IconPackRuntimeSnapshot(
            isHydrated = isHydrated,
            isPersistenceDegraded = isPersistenceDegraded,
            activePackPackageName = activePkg,
            activePackInfo = activeInfo,
            installedPacks = installedPacks,
            themedMonochromeFallback = committedConfig.themedMonochromeFallback,
            activeFilterXmlOrigin = activeFilter.xmlOrigin,
            activeFilterItemCount = activeFilter.exactItems.size + activeFilter.wildcardPackageItems.size,
            activeFilterCalendarCount = activeFilter.exactCalendars.size + activeFilter.packageCalendars.size,
            activeFilterBackCount = activeFilter.iconBacks.size,
            hasActiveMask = activeFilter.iconMasks.isNotEmpty(),
            hasActiveUpon = activeFilter.iconUpons.isNotEmpty(),
            activeScaleFactor = activeFilter.scaleFactor,
            searchableDrawableCount = searchableDrawables.size,
            overrides = committedConfig.overrides,
            resolvedAccentsByPackage = resolvedAccentsByPackage,
            cacheMetrics = IconCacheMetrics(
                ramHits = memStats.hits,
                ramMisses = memStats.misses,
                ramEvictions = memStats.evictions,
                ramEntries = memStats.entries,
                ramBytes = memStats.bytes,
                diskHits = diskStats.hits,
                diskMisses = diskStats.misses,
                diskWrites = diskStats.writes,
                diskCorruptRecovered = diskStats.corruptRecovered,
                uiThreadIoViolations = uiThreadIoViolationCount.get(),
            ),
            generation = snapshotGeneration,
            activeMonochromePalette = if (isHydrated && committedConfig.themedMonochromeFallback) {
                activeMonochromePalette
            } else {
                null
            },
            resolvedAccentsByApp = resolvedAccentsByApp,
            iconShape = committedConfig.iconShape,
            legacyReshapeMode = committedConfig.legacyReshapeMode,
        )
        mutableState.value = snapshot
        onSnapshotPublished(snapshot)
    }

    private fun discoverInstalledPacksFiltered(): List<IconPackInfo> {
        val homePkgs = safeHomePackages()
        val discovered = try {
            packGateway.discoverInstalledIconPacks()
        } catch (e: Exception) {
            onErrorLogger("Failed discovering installed icon packs", e)
            emptyList()
        }
        if (discovered.isEmpty()) return emptyList()
        val deduped = LinkedHashMap<String, IconPackInfo>(discovered.size)
        for (pack in discovered) {
            if (pack.packageName != ownPackageName &&
                pack.packageName !in homePkgs &&
                pack.packageName !in deduped
            ) {
                deduped[pack.packageName] = pack
            }
        }
        return deduped.values.sortedWith(
            compareBy<IconPackInfo> { asciiLowercase(it.label) }.thenBy { it.packageName },
        )
    }

    private fun safeHomePackages(): Set<String> = try {
        homePackagesProvider()
    } catch (e: Exception) {
        onErrorLogger("Failed querying CATEGORY_HOME packages", e)
        emptySet()
    }

    private fun safeGetPackVersionCode(packPackageName: String): Long? = try {
        packGateway.getPackVersionCode(packPackageName)
    } catch (e: Exception) {
        onErrorLogger("Failed querying pack versionCode for $packPackageName", e)
        null
    }

    private fun safeGetInstalledAppVersionCode(packageName: String): Long? = try {
        systemGateway.getInstalledAppVersionCode(packageName)
    } catch (e: Exception) {
        onErrorLogger("Failed querying app versionCode for $packageName", e)
        null
    }

    private fun safeLoadAppFilter(packPackageName: String): AppFilterDefinition = try {
        packGateway.loadAppFilter(packPackageName)
    } catch (e: Exception) {
        onErrorLogger("Failed loading appfilter for $packPackageName", e)
        AppFilterDefinition.EMPTY
    }

    private fun safeLoadSearchableDrawables(
        packPackageName: String,
        filter: AppFilterDefinition,
    ): Set<String> = try {
        packGateway.loadSearchableDrawableCatalog(packPackageName, filter)
    } catch (e: Exception) {
        onErrorLogger("Failed loading drawable catalog for $packPackageName", e)
        filter.referencedDrawables
    }

    private fun safeLoadPackDrawable(
        packPackageName: String,
        drawableName: String,
        iconShape: IconShapeSpec = IconShapeSpec.DEFAULT,
        legacyReshapeMode: LegacyIconReshapeMode = LegacyIconReshapeMode.OFF,
    ): RawBitmapData<TBitmap>? = try {
        if (iconShape == IconShapeSpec.DEFAULT && legacyReshapeMode == LegacyIconReshapeMode.OFF) {
            packGateway.loadPackDrawable(packPackageName, drawableName, targetIconSizePx)
        } else {
            packGateway.loadPackDrawable(
                packPackageName = packPackageName,
                drawableName = drawableName,
                targetSizePx = targetIconSizePx,
                iconShape = iconShape,
                legacyReshapeMode = legacyReshapeMode,
            )
        }
    } catch (e: Exception) {
        onErrorLogger("Failed loading drawable $drawableName from $packPackageName", e)
        null
    }

    private fun safeResolveMonochromePalette(): MonochromePalette = try {
        systemGateway.resolveMonochromePalette()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        onErrorLogger("Failed resolving monochrome palette", e)
        MonochromePalette.DEFAULT_LIGHT
    }

    private fun safeLoadSystemIcon(
        packageName: String,
        activityName: String?,
        preferMonochrome: Boolean,
        monochromePalette: MonochromePalette?,
        userId: Int,
        iconShape: IconShapeSpec = IconShapeSpec.DEFAULT,
        legacyReshapeMode: LegacyIconReshapeMode = LegacyIconReshapeMode.OFF,
        applyIconShape: Boolean = true,
        applyUserBadge: Boolean = true,
    ): RawBitmapData<TBitmap>? = try {
        systemGateway.loadSystemAppIcon(
            packageName = packageName,
            activityName = activityName,
            targetSizePx = targetIconSizePx,
            preferMonochrome = preferMonochrome,
            monochromePalette = monochromePalette,
            userId = userId,
            iconShape = iconShape,
            legacyReshapeMode = legacyReshapeMode,
            applyIconShape = applyIconShape,
            applyUserBadge = applyUserBadge,
        )
    } catch (e: Exception) {
        onErrorLogger("Failed loading system icon for $packageName@u$userId", e)
        null
    }

    private fun safeReshapePackComposedIcon(
        raw: RawBitmapData<TBitmap>,
        iconShape: IconShapeSpec,
        legacyReshapeMode: LegacyIconReshapeMode,
    ): RawBitmapData<TBitmap> = try {
        systemGateway.reshapePackComposedIcon(
            raw = raw,
            iconShape = iconShape,
            legacyReshapeMode = legacyReshapeMode,
        )
    } catch (e: Exception) {
        onErrorLogger("Failed reshaping composed icon with shape=${iconShape.cacheToken}", e)
        raw
    }

    private fun safeApplyUserBadgeIfNeeded(
        raw: RawBitmapData<TBitmap>,
        userId: Int,
    ): RawBitmapData<TBitmap> {
        if (userId <= AppProfileKey.PERSONAL_USER_ID) return raw
        return try {
            systemGateway.applyUserBadgeIfNeeded(raw, userId)
        } catch (e: Exception) {
            onErrorLogger("Failed applying user badge for u$userId", e)
            raw
        }
    }

    private fun recordIoThreadCheck() {
        if (mainThreadCheck.isMainThread()) {
            uiThreadIoViolationCount.incrementAndGet()
        }
    }

    companion object {
        const val DEFAULT_OWN_PACKAGE_NAME: String = "com.switchr.app"
        const val MIN_ICON_SIZE_PX: Int = 96
        const val MAX_ICON_SIZE_PX: Int = 256
        const val DEFAULT_TARGET_ICON_SIZE_PX: Int = 192
        const val DEFAULT_MAX_MEMORY_CACHE_BYTES: Long = 12L * 1024L * 1024L
        const val MAX_PREWARM_CONCURRENCY: Int = 4
        const val DEFAULT_SEARCH_LIMIT: Int = 60
    }
}
