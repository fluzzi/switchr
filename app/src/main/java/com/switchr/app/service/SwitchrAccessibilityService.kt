package com.switchr.app.service

import android.accessibilityservice.AccessibilityService
import android.content.ComponentName
import android.content.Intent
import android.content.pm.LauncherApps
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Rect
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.os.UserHandle
import android.provider.Settings
import android.util.Log
import android.view.WindowInsets
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityWindowInfo
import android.view.inputmethod.InputMethodManager
import com.switchr.app.iconpack.IconPackMruPrewarmCoordinator
import com.switchr.app.iconpack.IconPackRepository
import com.switchr.app.iconpack.IconPackRuntimeHub
import com.switchr.app.iconpack.IconPackRuntimeSnapshot
import com.switchr.app.iconpack.SwitchrIconPackStoreProvider
import com.switchr.app.model.AppProfileKey
import com.switchr.app.model.EdgeSide
import com.switchr.app.model.HostedAppIdentityResolver
import com.switchr.app.model.SwitcherItemModel
import com.switchr.app.model.SwitcherRenderState
import com.switchr.app.model.WebApkIdentityResolver
import com.switchr.app.mru.AndroidGlobalActionPerformer
import com.switchr.app.mru.AndroidHomePackageResolver
import com.switchr.app.mru.AndroidUserHandleBridge
import com.switchr.app.mru.AppSwitcherActionCoordinator
import com.switchr.app.mru.GlobalActionPerformer
import com.switchr.app.mru.ImePackageExtractor
import com.switchr.app.mru.MruEngine
import com.switchr.app.mru.MruRuntimeCommand
import com.switchr.app.mru.MruRuntimeHub
import com.switchr.app.mru.MruRuntimeSnapshot
import com.switchr.app.mru.PrivilegedMruSyncCoordinator
import com.switchr.app.mru.QuickSwitchOutcome
import com.switchr.app.mru.SwitchrMruStoreProvider
import com.switchr.app.mru.SystemActionResult
import com.switchr.app.mru.SystemGlobalAction
import com.switchr.app.mru.TriggerMruSyncCoordinator
import com.switchr.app.privileged.LaunchAppResult
import com.switchr.app.privileged.PrivilegedCapabilityState
import com.switchr.app.privileged.RunningTasksSnapshot
import com.switchr.app.privileged.ShizukuController
import com.switchr.app.privileged.ShizukuDiagnosticsSnapshot
import com.switchr.app.privileged.SwitchrPrivilegedStoreProvider
import com.switchr.app.render.AndroidLraHapticsPerformer
import com.switchr.app.render.AndroidOverScrollerAdapter
import com.switchr.app.render.AndroidWindowSwitcherRenderer
import com.switchr.app.render.ChoreographerFrameClockDriver
import com.switchr.app.render.DelegatedBackVisualState
import com.switchr.app.render.HandlerGestureTimerScheduler
import com.switchr.app.render.NoOpSwitcherRenderer
import com.switchr.app.render.OverlayTouchListener
import com.switchr.app.render.SlidebarViewportSnapshot
import com.switchr.app.render.SwitcherActionExecutor
import com.switchr.app.render.SwitcherClock
import com.switchr.app.render.SwitcherConfig
import com.switchr.app.render.SwitcherConfigRepository
import com.switchr.app.render.SwitcherRenderer
import com.switchr.app.render.SwitcherRuntimeHub
import com.switchr.app.render.SwitcherSessionCoordinator
import com.switchr.app.render.SwitcherTelemetryState
import com.switchr.app.render.SwitchrSwitcherConfigStoreProvider
import com.switchr.app.trigger.EdgeTouchStreamListener
import com.switchr.app.trigger.EdgeTriggerConfig
import com.switchr.app.trigger.EdgeTriggerConfigRepository
import com.switchr.app.trigger.EdgeTriggerDiagnosticsState
import com.switchr.app.trigger.EdgeTriggerOverlayCoordinator
import com.switchr.app.trigger.EdgeTriggerPersistenceSnapshot
import com.switchr.app.trigger.EdgeTriggerRuntimeHub
import com.switchr.app.trigger.ForegroundCoordinatorState
import com.switchr.app.trigger.ForegroundResolutionCoordinator
import com.switchr.app.trigger.ForegroundWinEventOutcome
import com.switchr.app.trigger.ObservedWindow
import com.switchr.app.trigger.PendingLaunchState
import com.switchr.app.trigger.ScreenRect
import com.switchr.app.trigger.SplitScreenVisibleAppsTracker
import com.switchr.app.trigger.SwitchrEdgeTriggerStoreProvider
import com.switchr.app.trigger.WindowKind
import com.switchr.app.trigger.WindowManagerEdgeTriggerController
import com.switchr.app.trigger.WindowSnapshotAnalyzer
import java.util.Collections
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

data class ServiceConnectionState(
    val isConnected: Boolean = false,
    val lastForegroundPackage: String? = null,
    val sessionId: Long = 0L,
)

/**
 * Pure JVM lifecycle coordinator guarding session transitions with monotonic session tokens.
 */
internal class AccessibilitySessionCoordinator(
    private val ownPackageName: String,
    private val renderer: SwitcherRenderer,
    private val stateFlow: MutableStateFlow<ServiceConnectionState>,
    private val nextSessionId: () -> Long,
    private val onErrorLogger: (String, Exception) -> Unit = { _, _ -> },
) {
    @Volatile
    private var boundSessionId: Long = 0L

    fun onConnected(): Long {
        val id = nextSessionId()
        boundSessionId = id
        stateFlow.update {
            ServiceConnectionState(
                isConnected = true,
                lastForegroundPackage = null,
                sessionId = id,
            )
        }
        return id
    }

    fun onEvent(eventType: Int, eventPackageName: String?) {
        val activeSessionId = boundSessionId
        if (activeSessionId == 0L) return

        val snapshot = stateFlow.value
        if (!snapshot.isConnected || snapshot.sessionId != activeSessionId) return
        if (eventType != WINDOW_STATE_CHANGED_EVENT_TYPE) return

        val pkg = eventPackageName?.trim().orEmpty()
        if (pkg.isEmpty() || pkg == ownPackageName) return

        stateFlow.update { current ->
            if (current.isConnected && current.sessionId == activeSessionId) {
                current.copy(lastForegroundPackage = pkg)
            } else {
                current
            }
        }
    }

    fun onDisconnected() {
        val closingSessionId = boundSessionId
        boundSessionId = 0L
        try {
            renderer.dismiss()
        } catch (e: Exception) {
            onErrorLogger("Renderer dismiss failed during teardown", e)
        } finally {
            if (closingSessionId != 0L) {
                stateFlow.update { current ->
                    if (current.sessionId == closingSessionId) {
                        ServiceConnectionState()
                    } else {
                        current
                    }
                }
            }
        }
    }

    internal companion object {
        const val WINDOW_STATE_CHANGED_EVENT_TYPE: Int = AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED
    }
}

/**
 * AccessibilityService hosting native TYPE_ACCESSIBILITY_OVERLAY edge strips and querying
 * strictly window geometry metadata without inspecting UI node trees.
 */
class SwitchrAccessibilityService : AccessibilityService() {

    private val fallbackRenderer = NoOpSwitcherRenderer()

    @Volatile
    private var activeWindowRenderer: AndroidWindowSwitcherRenderer? = null

    private val renderer: SwitcherRenderer = object : SwitcherRenderer {
        override val currentState: SwitcherRenderState
            get() = activeWindowRenderer?.currentState ?: fallbackRenderer.currentState

        override fun render(state: SwitcherRenderState) {
            (activeWindowRenderer ?: fallbackRenderer).render(state)
        }

        override fun renderFrame(
            state: SwitcherRenderState,
            viewport: SlidebarViewportSnapshot,
        ) {
            (activeWindowRenderer ?: fallbackRenderer).renderFrame(state, viewport)
        }

        override fun triggerQuickFlipFeedback(edge: EdgeSide, targetItem: SwitcherItemModel) {
            (activeWindowRenderer ?: fallbackRenderer).triggerQuickFlipFeedback(edge, targetItem)
        }

        override fun applyVisualConfig(config: SwitcherConfig) {
            (activeWindowRenderer ?: fallbackRenderer).applyVisualConfig(config)
        }

        override fun setSlidebarViewportState(viewport: SlidebarViewportSnapshot) {
            (activeWindowRenderer ?: fallbackRenderer).setSlidebarViewportState(viewport)
        }

        override fun renderDelegatedBack(state: DelegatedBackVisualState) {
            (activeWindowRenderer ?: fallbackRenderer).renderDelegatedBack(state)
        }

        override fun triggerCloseUnsupportedFeedback(edge: EdgeSide, targetItem: SwitcherItemModel) {
            (activeWindowRenderer ?: fallbackRenderer).triggerCloseUnsupportedFeedback(edge, targetItem)
        }

        override fun triggerSplitScreenUnsupportedFeedback(targetItem: SwitcherItemModel) {
            (activeWindowRenderer ?: fallbackRenderer).triggerSplitScreenUnsupportedFeedback(targetItem)
        }

        override fun setOverlayInteractive(interactive: Boolean) {
            (activeWindowRenderer ?: fallbackRenderer).setOverlayInteractive(interactive)
        }

        override fun setOverlayTouchListener(listener: OverlayTouchListener?) {
            (activeWindowRenderer ?: fallbackRenderer).setOverlayTouchListener(listener)
        }

        override fun dismiss() {
            activeWindowRenderer?.dismiss()
            fallbackRenderer.dismiss()
        }
    }

    private val resolvedOwnPackage: String by lazy {
        runCatching { packageName }.getOrDefault(DEFAULT_PACKAGE_NAME)
    }

    private val coordinator: AccessibilitySessionCoordinator by lazy {
        AccessibilitySessionCoordinator(
            ownPackageName = resolvedOwnPackage,
            renderer = renderer,
            stateFlow = mutableConnectionState,
            nextSessionId = { sessionCounter.incrementAndGet() },
            onErrorLogger = { message, error -> Log.e(TAG, message, error) },
        )
    }

    @Volatile
    private var instanceSessionId: Long = 0L

    private var serviceScope: CoroutineScope? = null
    private var overlayCoordinator: EdgeTriggerOverlayCoordinator? = null
    private var switcherCoordinator: SwitcherSessionCoordinator? = null
    private var edgeTriggerConfigRepo: EdgeTriggerConfigRepository? = null
    private var switcherConfigRepo: SwitcherConfigRepository? = null
    private var mruEngine: MruEngine? = null
    private var iconPackRepository: IconPackRepository<Bitmap>? = null
    private var actionCoordinator: AppSwitcherActionCoordinator? = null
    private var shizukuController: ShizukuController? = null
    private var actionChannel: Channel<() -> Unit>? = null
    private var sessionMainHandler: Handler? = null
    private var privilegedRefreshFlow: MutableSharedFlow<Unit>? = null
    private var sessionDebugTracer: ServiceDebugTracer? = null
    private var registeredLauncherApps: LauncherApps? = null
    private var launcherAppsCallback: LauncherApps.Callback? = null
    private val tempBoundsRect = Rect()
    private val sessionObservedImePackages: MutableSet<String> = Collections.synchronizedSet(mutableSetOf())

    @Volatile
    private var knownNonAppPackages: Set<String> = WindowSnapshotAnalyzer.DEFAULT_NON_APP_PACKAGES

    @Volatile
    private var cachedHomePackages: Set<String> = emptySet()

    @Volatile
    private var cachedValidForegroundPackages: Set<String>? = null

    @Volatile
    private var cachedValidForegroundApps: Set<AppProfileKey>? = null

    @Volatile
    private var cachedUniqueProfileUserIds: Map<String, Int> = emptyMap()

    @Volatile
    private var cachedDualSecondaryProfileUserIds: Map<String, Int> = emptyMap()

    @Volatile
    private var cachedMultiProfilePackages: Set<String> = emptySet()

    @Volatile
    private var cachedUniqueInstalledWebApk: AppProfileKey? = null

    @Volatile
    private var latestObservedWindows: List<ObservedWindow> = emptyList()

    @Volatile
    private var lastObservedScreenBounds: ScreenRect = ScreenRect.EMPTY

    @Volatile
    private var lastDispatchedVisibleSplitApps: Set<AppProfileKey>? = null

    @Volatile
    private var lastObservedShizukuVisibleApps: Set<AppProfileKey> = emptySet()

    private val foregroundCoordinator = ForegroundResolutionCoordinator()
    private val splitVisibleAppsTracker = SplitScreenVisibleAppsTracker()

    override fun onServiceConnected() {
        super.onServiceConnected()
        teardownTriggerSession(restoreSystemBackOnDisconnect = false)

        val sessionId = coordinator.onConnected()
        instanceSessionId = sessionId
        foregroundCoordinator.clear()
        splitVisibleAppsTracker.clear()
        lastObservedScreenBounds = ScreenRect.EMPTY
        lastDispatchedVisibleSplitApps = null
        lastObservedShizukuVisibleApps = emptySet()
        latestObservedWindows = emptyList()
        sessionObservedImePackages.clear()
        refreshKnownNonAppPackages()
        refreshHomePackagesCache()

        runtimeHub.onSessionConnected(sessionId = sessionId)

        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        serviceScope = scope

        val engine = SwitchrMruStoreProvider.getOrCreateEngine(applicationContext)
        mruEngine = engine
        rebuildValidForegroundPackagesCache(engine.state.value)
        val iconRepo = SwitchrIconPackStoreProvider.getOrCreateRepository(applicationContext)
        iconPackRepository = iconRepo
        val configRepo = SwitchrSwitcherConfigStoreProvider.getOrCreateRepository(applicationContext)
        switcherConfigRepo = configRepo
        val triggerRepo = SwitchrEdgeTriggerStoreProvider.getOrCreateRepository(applicationContext)
        edgeTriggerConfigRepo = triggerRepo

        scope.launch {
            triggerRepo.hydrate()
        }
        scope.launch {
            iconRepo.refreshInstalledPacks()
        }
        scope.launch {
            configRepo.hydrate()
        }

        val localPrivilegedController = SwitchrPrivilegedStoreProvider.getOrCreateController(applicationContext)
        shizukuController = localPrivilegedController
        localPrivilegedController.notifyForegroundIsHome(isHome = false, uptimeMs = SystemClock.uptimeMillis())
        val localPrivilegedRepo = SwitchrPrivilegedStoreProvider.getOrCreateRepository(applicationContext)
        switcherRuntimeHub.publishPrivilegedCapability(localPrivilegedController.capabilityState)
        switcherRuntimeHub.publishShizukuDiagnostics(localPrivilegedController.diagnosticsSnapshot)
        scope.launch(Dispatchers.IO) {
            if (instanceSessionId == sessionId) {
                localPrivilegedRepo.hydrate()
                if (instanceSessionId == sessionId) {
                    val cap = localPrivilegedController.refreshStatus()
                    if (cap is PrivilegedCapabilityState.ShizukuReady &&
                        instanceSessionId == sessionId
                    ) {
                        runCatching { localPrivilegedController.querySystemBackGestureState() }
                    }
                }
            }
        }

        val mainHandler = Handler(Looper.getMainLooper())
        sessionMainHandler = mainHandler
        val localActionChannel = Channel<() -> Unit>(Channel.UNLIMITED)
        actionChannel = localActionChannel
        scope.launch(Dispatchers.IO) {
            for (task in localActionChannel) {
                if (instanceSessionId != sessionId) break
                runCatching { task() }.onFailure { err ->
                    Log.e(TAG, "Serialized switcher action task failed", err)
                }
            }
        }

        val localRefreshFlow = MutableSharedFlow<Unit>(
            replay = 0,
            extraBufferCapacity = 1,
            onBufferOverflow = BufferOverflow.DROP_OLDEST,
        )
        privilegedRefreshFlow = localRefreshFlow

        val localDebugTracer = ServiceDebugTracer(
            hub = debugTraceHub,
            clock = { SystemClock.uptimeMillis() },
            logSink = { line -> Log.d(DEBUG_TAG, line) },
            isSessionValid = { instanceSessionId == sessionId },
        )
        sessionDebugTracer = localDebugTracer

        val tracingPrivilegedController = TracingPrivilegedController(
            delegate = localPrivilegedController,
            activeBackendProvider = { shizukuDiagnosticsState.value.activeBackend },
            tracer = localDebugTracer,
        )

        val rawGlobalActionPerformer = AndroidGlobalActionPerformer(this)
        val localActionCoordinator = AppSwitcherActionCoordinator(
            sessionId = sessionId,
            isSessionActive = { id -> instanceSessionId == id },
            globalActionPerformer = GlobalActionPerformer { action ->
                val performed = rawGlobalActionPerformer.perform(action)
                if (performed && action == SystemGlobalAction.HOME) {
                    localPrivilegedController.notifyGlobalHomeDispatched(SystemClock.uptimeMillis())
                }
                performed
            },
            privilegedController = localPrivilegedController,
            onAppNotFound = { missingApp ->
                scope.launch {
                    val retainOverrides = engine.state.value.launchableApps.any {
                        it.packageName == missingApp.packageName && it.userId != missingApp.userId
                    }
                    engine.onPackageRemoved(missingApp.packageName, missingApp.userId)
                    iconRepo.onPackageRemoved(
                        packageName = missingApp.packageName,
                        userId = missingApp.userId,
                        retainOverrides = retainOverrides,
                    )
                }
            },
            onErrorLogger = { message, error -> Log.e(TAG, message, error) },
        )
        actionCoordinator = localActionCoordinator

        val windowRenderer = AndroidWindowSwitcherRenderer(
            service = this,
            iconPackRepoProvider = { iconPackRepository },
            coroutineScope = scope,
            onErrorLogger = { message, error -> Log.e(TAG, message, error) },
        )
        activeWindowRenderer = windowRenderer

        val localSwitcherCoordinator = SwitcherSessionCoordinator(
            sessionId = sessionId,
            isSessionActive = { id -> instanceSessionId == id },
            renderer = windowRenderer,
            actionCoordinator = localActionCoordinator,
            triggerRuntimeHub = runtimeHub,
            switcherRuntimeHub = switcherRuntimeHub,
            clock = SwitcherClock { SystemClock.uptimeMillis() },
            timerScheduler = HandlerGestureTimerScheduler(Looper.getMainLooper()) { token, uptime ->
                switcherCoordinator
                    ?.takeIf { instanceSessionId == sessionId }
                    ?.onTimerTick(token, uptime)
            },
            frameClockDriver = ChoreographerFrameClockDriver(),
            hapticPerformer = AndroidLraHapticsPerformer(applicationContext),
            scrollerPort = AndroidOverScrollerAdapter(applicationContext),
            onDelegatedBack = {
                runCatching { performGlobalAction(GLOBAL_ACTION_BACK) }.getOrDefault(false)
            },
            mruSnapshotProvider = { engine.state.value },
            homePackagesProvider = { cachedHomePackages },
            onErrorLogger = { message, error -> Log.e(TAG, message, error) },
            actionExecutor = SwitcherActionExecutor { task ->
                instanceSessionId == sessionId && localActionChannel.trySend(task).isSuccess
            },
            uiThreadPoster = { uiBlock ->
                mainHandler.post {
                    if (instanceSessionId == sessionId) {
                        uiBlock()
                    }
                }
            },
            ownPackageName = resolvedOwnPackage,
            liveForegroundAppProvider = { resolveEffectiveLiveForegroundApp() },
            liveOriginIsUnresolvedExternalAppProvider = {
                isServiceLiveOriginUnresolvedExternalApp(
                    fgState = foregroundCoordinator.state,
                    shizukuSnap = shizukuController?.peekCachedRunningTasksSnapshot(),
                    ownPackageName = resolvedOwnPackage,
                    knownNonAppPackages = knownNonAppPackages,
                )
            },
            liveVisibleForegroundAppsProvider = {
                computeLiveVisibleSplitApps(
                    screenBounds = cachedScreenBoundsOrRead(),
                    windowsList = latestObservedWindows,
                )
            },
            onGestureStarted = {
                reconcileActiveWindowAndSyncMru(
                    observedWindows = latestObservedWindows,
                    nowUptimeMs = SystemClock.uptimeMillis(),
                    emitRefreshIfCacheExpired = true,
                )
            },
            onItemClosed = { closedItem ->
                val secondaryKey = closedItem.secondaryProfileKey
                if (secondaryKey != null) {
                    foregroundCoordinator.onAppsInvalidated(
                        closedItem.primaryProfileKey,
                        secondaryKey,
                    )
                    splitVisibleAppsTracker.onAppsInvalidated(
                        closedItem.primaryProfileKey,
                        secondaryKey,
                    )
                } else {
                    foregroundCoordinator.onAppsInvalidated(closedItem.primaryProfileKey)
                    splitVisibleAppsTracker.onAppsInvalidated(closedItem.primaryProfileKey)
                }
                shizukuController?.invalidateRunningTasksCache()
                syncVisibleSplitAppsWithMru(
                    screenBounds = cachedScreenBoundsOrRead(),
                    windowsList = latestObservedWindows,
                )
                scope.launch(Dispatchers.IO) {
                    if (instanceSessionId == sessionId) {
                        engine.onAppForceClosed(closedItem.packageName, closedItem.userId)
                        if (closedItem.secondaryPackageName != null) {
                            engine.onAppForceClosed(
                                closedItem.secondaryPackageName,
                                closedItem.secondaryUserId,
                            )
                        }
                        localRefreshFlow.tryEmit(Unit)
                    }
                }
            },
            debugTier1Provider = {
                normalizeTier1ExternalForegroundApp(
                    currentForegroundApp = foregroundCoordinator.state.currentForegroundApp,
                    knownNonAppPackages = knownNonAppPackages,
                )?.toDiagnosticToken()
            },
            debugTier2Provider = {
                val shizukuSnap = shizukuController?.peekCachedRunningTasksSnapshot()
                if (shizukuSnap != null && shizukuSnap.isTopTaskVisible) {
                    normalizeTier2ShizukuForegroundApp(
                        shizukuTopTaskApp = shizukuSnap.topTaskApp,
                        ownPackageName = resolvedOwnPackage,
                        knownNonAppPackages = knownNonAppPackages,
                    )?.toDiagnosticToken()
                } else {
                    null
                }
            },
            gestureTraceSink = localDebugTracer,
            liveOriginIsHomeProvider = {
                val fgState = foregroundCoordinator.state
                val shizukuSnap = shizukuController?.peekCachedRunningTasksSnapshot()
                val tier2VisibleAndNewer = shizukuSnap != null &&
                    shizukuSnap.isTopTaskVisible &&
                    normalizeTier2ShizukuForegroundApp(
                        shizukuTopTaskApp = shizukuSnap.topTaskApp,
                        ownPackageName = resolvedOwnPackage,
                        knownNonAppPackages = knownNonAppPackages,
                    ) != null &&
                    shizukuSnap.capturedAtUptimeMs > fgState.tier1UpdatedAtUptimeMs
                fgState.isConfirmedHomeWithoutPackage &&
                    fgState.currentForegroundPackage == null &&
                    !tier2VisibleAndNewer
            },
            onLaunchAttemptConfirmedWithOriginApp = { primaryApp, secondaryApp, originApp, attemptStartedAtUptimeMs, isConfirmedSplitEntry ->
                if (instanceSessionId == sessionId) {
                    handleConfirmedLaunch(
                        primaryPackage = primaryApp.packageName,
                        secondaryPackage = secondaryApp?.packageName,
                        attemptStartedAtUptimeMs = attemptStartedAtUptimeMs,
                        primaryUserId = primaryApp.userId,
                        secondaryUserId = secondaryApp?.userId ?: AppProfileKey.PERSONAL_USER_ID,
                        originForegroundApp = originApp,
                        isConfirmedSplitEntry = isConfirmedSplitEntry,
                    )
                }
            },
            onGlobalHomeConfirmed = { attemptStartedAtUptimeMs ->
                if (instanceSessionId == sessionId) {
                    handleGlobalHomeConfirmed(attemptStartedAtUptimeMs)
                }
            },
            isSplitScreenActiveProvider = {
                val bounds = cachedScreenBoundsOrRead()
                WindowSnapshotAnalyzer.isSplitScreenMultiWindowActive(bounds, latestObservedWindows)
            },
            onTogglePinItem = { edge, targetItem ->
                val activeEngine = mruEngine
                val activeScope = serviceScope
                if (activeEngine != null && activeScope != null && instanceSessionId == sessionId) {
                    activeScope.launch(Dispatchers.IO) {
                        if (instanceSessionId == sessionId) {
                            activeEngine.togglePinFromEdge(
                                edge = edge,
                                packageName = targetItem.packageName,
                                userId = targetItem.userId,
                                activityName = targetItem.activityName,
                                secondaryPackageName = targetItem.secondaryPackageName,
                                secondaryUserId = targetItem.secondaryUserId,
                            )
                        }
                    }
                }
            },
            onRemoveMruItem = { targetItem ->
                val activeEngine = mruEngine
                val activeScope = serviceScope
                if (activeEngine != null && activeScope != null && instanceSessionId == sessionId) {
                    activeScope.launch(Dispatchers.IO) {
                        if (instanceSessionId == sessionId) {
                            activeEngine.onAppForceClosed(targetItem.packageName, targetItem.userId)
                        }
                    }
                }
            },
            onOpenAppInfo = { targetItem ->
                if (instanceSessionId == sessionId) {
                    openAppDetailsScreen(targetItem)
                }
            },
            onSplitScreenLaunchResult = { splitOutcome ->
                Log.i(MRU_TAG, "splitScreenLaunch=$splitOutcome")
            },
            onSplitScreenLaunchResultDetailed = { splitOutcome, primaryApp, secondaryApp, originApp ->
                if (instanceSessionId == sessionId && splitOutcome.splitEntryConfirmed) {
                    val nowMs = SystemClock.uptimeMillis()
                    if (secondaryApp != null && primaryApp != secondaryApp) {
                        splitVisibleAppsTracker.onSplitPairConfirmed(
                            primary = primaryApp,
                            secondary = secondaryApp,
                            nowUptimeMs = nowMs,
                        )
                        syncVisibleSplitAppsWithMru(
                            screenBounds = cachedScreenBoundsOrRead(),
                            windowsList = latestObservedWindows,
                            nowUptimeMs = nowMs,
                            effectiveForegroundOverride = secondaryApp,
                        )
                    } else if (secondaryApp == null) {
                        val resolvedOrigin = originApp?.takeIf {
                            it != primaryApp &&
                                it.packageName != resolvedOwnPackage &&
                                it.packageName !in cachedHomePackages
                        } ?: resolveEffectiveLiveForegroundApp(nowMs)?.takeIf {
                            it != primaryApp &&
                                it.packageName != resolvedOwnPackage &&
                                it.packageName !in cachedHomePackages
                        }
                        if (resolvedOrigin != null) {
                            splitVisibleAppsTracker.onSplitPairConfirmed(
                                primary = resolvedOrigin,
                                secondary = primaryApp,
                                nowUptimeMs = nowMs,
                            )
                            syncVisibleSplitAppsWithMru(
                                screenBounds = cachedScreenBoundsOrRead(),
                                windowsList = latestObservedWindows,
                                nowUptimeMs = nowMs,
                                effectiveForegroundOverride = primaryApp,
                            )
                        }
                    }
                }
            },
        )
        switcherCoordinator = localSwitcherCoordinator
        windowRenderer.onBackPressedDelegate = { localSwitcherCoordinator.onOverlayBackPressed() }

        val touchStreamListener = EdgeTouchStreamListener { edge, role, action, rawX, rawY, eventTimeMs, switchrBounds, delegatedBackZones, screenBounds, density ->
            localSwitcherCoordinator.onEdgeTouch(
                edge = edge,
                role = role,
                action = action,
                rawX = rawX,
                rawY = rawY,
                eventTimeMs = eventTimeMs,
                switchrBounds = switchrBounds,
                delegatedBackZones = delegatedBackZones,
                screenBounds = screenBounds,
                density = density,
            )
        }

        val localCoordinator = EdgeTriggerOverlayCoordinator(
            sessionId = sessionId,
            ownPackageName = resolvedOwnPackage,
            runtimeHub = runtimeHub,
            bridge = WindowManagerEdgeTriggerController(
                service = this,
                onSwipeCaptured = { capture, role ->
                    overlayCoordinator
                        ?.takeIf { instanceSessionId == sessionId }
                        ?.onSwipeCaptured(capture, role)
                },
                onErrorLogger = { message, error -> Log.e(TAG, message, error) },
                touchStreamListener = touchStreamListener,
            ),
            onDelegatedBack = {
                runCatching { performGlobalAction(GLOBAL_ACTION_BACK) }.getOrDefault(false)
            },
            onErrorLogger = { message, error -> Log.e(TAG, message, error) },
        )
        overlayCoordinator = localCoordinator

        registerLauncherAppsCallback(
            scope = scope,
            engine = engine,
            iconRepo = iconRepo,
            sessionId = sessionId,
        )

        TriggerMruSyncCoordinator.start(
            scope = scope,
            mruEngine = engine,
            triggerHub = runtimeHub,
            isSessionValid = { instanceSessionId == sessionId },
        )
        IconPackMruPrewarmCoordinator.start(
            scope = scope,
            mruEngine = engine,
            iconPackRepo = iconRepo,
            isSessionValid = { instanceSessionId == sessionId },
        )
        PrivilegedMruSyncCoordinator.start(
            scope = scope,
            ioDispatcher = Dispatchers.IO,
            mruEngine = engine,
            privilegedController = tracingPrivilegedController,
            diagnosticsFlow = shizukuDiagnosticsState,
            externalRefreshSignals = localRefreshFlow,
            isSessionValid = { instanceSessionId == sessionId },
            onRunningTasksObserved = { snap ->
                if (instanceSessionId == sessionId) {
                    val privOutcome = foregroundCoordinator.onPrivilegedTopTaskObserved(
                        topPackageName = snap.topTaskPackage,
                        topUserId = snap.topTaskUserId,
                        isVisible = snap.isTopTaskVisible,
                        topActivityIsWebApkHost = snap.topTaskIsWebApkHost,
                        nowUptimeMs = snap.capturedAtUptimeMs,
                        ownPackageName = resolvedOwnPackage,
                        homePackages = cachedHomePackages,
                        topActivityIsHostedStub = snap.topTaskIsHostedStub,
                        topActivityIsExplicitHostOwn = snap.topTaskIsExplicitHostOwn,
                        observedWindows = latestObservedWindows,
                    )
                    val deferredApp = privOutcome.deferredResolvedApp
                    val correctedApp = privOutcome.correctedWorkProfileApp
                    if (deferredApp != null) {
                        val nonAppPkgs = knownNonAppPackages
                        engine.enqueueWindowStateChanged(
                            eventType = WindowSnapshotAnalyzer.TYPE_WINDOW_STATE_CHANGED_EVENT,
                            eventWindowId = -1,
                            eventPackageName = deferredApp.packageName,
                            observedWindows = latestObservedWindows,
                            dynamicImePackages = nonAppPkgs,
                            eventUserId = deferredApp.userId,
                        )
                        mainHandler.post {
                            if (instanceSessionId == sessionId) {
                                refreshOverlayEnvironment()
                            }
                        }
                    } else if (correctedApp != null) {
                        engine.enqueueProfileAttributionCorrection(
                            packageName = correctedApp.packageName,
                            fromUserId = privOutcome.correctedPreviousUserId,
                            toUserId = correctedApp.userId,
                            chainId = privOutcome.correctedChainId,
                            updateCurrentForeground = privOutcome.targetWindowIsActive,
                        )
                        mainHandler.post {
                            if (instanceSessionId == sessionId) {
                                refreshOverlayEnvironment()
                            }
                        }
                    } else if (privOutcome.confirmedChainId > 0L) {
                        engine.enqueueConfirmProvisionalProfile(
                            chainId = privOutcome.confirmedChainId,
                            resolvedUserId = privOutcome.confirmedResolvedUserId,
                        )
                    }
                    if (snap.visibleApps != lastObservedShizukuVisibleApps) {
                        lastObservedShizukuVisibleApps = snap.visibleApps
                        mainHandler.post {
                            if (instanceSessionId == sessionId) {
                                syncVisibleSplitAppsWithMru(
                                    screenBounds = cachedScreenBoundsOrRead(),
                                    windowsList = latestObservedWindows,
                                )
                            }
                        }
                    }
                }
            },
        )
        scope.launch {
            var wasReady =
                shizukuDiagnosticsState.value.capabilityState is PrivilegedCapabilityState.ShizukuReady
            shizukuDiagnosticsState.collect { diag ->
                if (instanceSessionId != sessionId) return@collect
                val isReady = diag.capabilityState is PrivilegedCapabilityState.ShizukuReady
                if (!isReady && wasReady) {
                    tracingPrivilegedController.onCapabilityLeftReady(diag.activeBackend)
                }
                wasReady = isReady
            }
        }

        scope.launch {
            runtimeHub.configFlow.collect {
                if (instanceSessionId == sessionId) {
                    refreshOverlayEnvironment()
                }
            }
        }
        scope.launch {
            var prevTracingEnabled = false
            configRepo.state.collect { cfg ->
                if (instanceSessionId == sessionId) {
                    debugTraceHub.setEnabled(cfg.debugTracingEnabled)
                    localSwitcherCoordinator.onSwitcherConfigUpdated(cfg)
                    if (!prevTracingEnabled &&
                        cfg.debugTracingEnabled &&
                        localPrivilegedController.capabilityState is PrivilegedCapabilityState.ShizukuReady
                    ) {
                        localRefreshFlow.tryEmit(Unit)
                    }
                    prevTracingEnabled = cfg.debugTracingEnabled
                }
            }
        }
        scope.launch {
            engine.state.collect { snapshot ->
                if (instanceSessionId == sessionId) {
                    rebuildValidForegroundPackagesCache(snapshot)
                    localSwitcherCoordinator.onMruSnapshotUpdated(snapshot)
                }
            }
        }
        scope.launch {
            iconRepo.state.collect { iconSnap ->
                if (instanceSessionId == sessionId) {
                    windowRenderer.onIconPackGenerationChanged(iconSnap.generation)
                }
            }
        }
        scope.launch {
            SwitchrNotificationListenerService.unreadBadges.collect { badgesByApp ->
                if (instanceSessionId == sessionId) {
                    engine.updateUnreadBadges(badgesByApp)
                }
            }
        }
        scope.launch {
            mruRuntimeHub.commandsFlow.collect { command ->
                if (instanceSessionId != sessionId) return@collect
                val activeActions = actionCoordinator ?: return@collect
                when (command) {
                    is MruRuntimeCommand.PerformGlobalAction -> {
                        localActionChannel.trySend {
                            if (instanceSessionId == sessionId) {
                                val attemptUptimeMs = SystemClock.uptimeMillis()
                                val result = activeActions.performSystemAction(command.action)
                                if (command.action == SystemGlobalAction.HOME &&
                                    result is SystemActionResult.Performed
                                ) {
                                    handleGlobalHomeConfirmed(attemptUptimeMs)
                                }
                                Log.i(MRU_TAG, "globalAction=${command.action} result=$result")
                            }
                        }
                    }

                    is MruRuntimeCommand.QuickSwitchPrevious -> {
                        val transitionMode = switcherRuntimeHub.configFlow.value.appLaunchTransitionMode
                        localActionChannel.trySend {
                            if (instanceSessionId == sessionId) {
                                val attemptUptimeMs = SystemClock.uptimeMillis()
                                val result = activeActions.quickSwitchToPrevious(
                                    engine.state.value,
                                    transitionMode = transitionMode,
                                )
                                if (result is QuickSwitchOutcome.Switched &&
                                    result.result is LaunchAppResult.Launched
                                ) {
                                    handleConfirmedLaunch(
                                        primaryPackage = result.target.packageName,
                                        secondaryPackage = result.target.secondaryPackageName,
                                        attemptStartedAtUptimeMs = attemptUptimeMs,
                                        primaryUserId = result.target.userId,
                                        secondaryUserId = result.target.secondaryUserId,
                                    )
                                }
                                Log.i(MRU_TAG, "quickSwitch result=$result")
                            }
                        }
                    }

                    is MruRuntimeCommand.SwitchToPackage -> {
                        val transitionMode = switcherRuntimeHub.configFlow.value.appLaunchTransitionMode
                        localActionChannel.trySend {
                            if (instanceSessionId == sessionId) {
                                val attemptUptimeMs = SystemClock.uptimeMillis()
                                val result = activeActions.switchToApp(
                                    packageName = command.packageName,
                                    transitionMode = transitionMode,
                                    userId = command.userId,
                                    activityName = command.activityName,
                                )
                                if (result is LaunchAppResult.Launched) {
                                    handleConfirmedLaunch(
                                        primaryPackage = command.packageName,
                                        secondaryPackage = null,
                                        attemptStartedAtUptimeMs = attemptUptimeMs,
                                        primaryUserId = command.userId,
                                    )
                                }
                                Log.i(
                                    MRU_TAG,
                                    "switchTo pkg=${command.packageName} userId=${command.userId} result=$result",
                                )
                            }
                        }
                    }

                    is MruRuntimeCommand.LaunchAdjacentPackage -> {
                        val transitionMode = switcherRuntimeHub.configFlow.value.appLaunchTransitionMode
                        localActionChannel.trySend {
                            if (instanceSessionId == sessionId) {
                                val attemptUptimeMs = SystemClock.uptimeMillis()
                                val result = activeActions.launchAdjacent(
                                    packageName = command.packageName,
                                    requestSplitScreenFirst = command.requestSplitScreenFirst,
                                    transitionMode = transitionMode,
                                    userId = command.userId,
                                    activityName = command.activityName,
                                )
                                if (result.launchResult is LaunchAppResult.Launched) {
                                    handleConfirmedLaunch(
                                        primaryPackage = command.packageName,
                                        secondaryPackage = null,
                                        attemptStartedAtUptimeMs = attemptUptimeMs,
                                        primaryUserId = command.userId,
                                        isConfirmedSplitEntry = result.splitScreenAttempted &&
                                            result.splitScreenResult is SystemActionResult.Performed,
                                    )
                                }
                                Log.i(
                                    MRU_TAG,
                                    "launchAdjacent pkg=${command.packageName} userId=${command.userId} splitFirst=${command.requestSplitScreenFirst} result=$result",
                                )
                            }
                        }
                    }

                    is MruRuntimeCommand.TogglePinFromSlidebar -> {
                        val res = engine.togglePinFromEdge(
                            edge = command.edge,
                            packageName = command.packageName,
                            userId = command.userId,
                            activityName = command.activityName,
                            secondaryPackageName = command.secondaryPackageName,
                            secondaryUserId = command.secondaryUserId,
                        )
                        Log.i(
                            MRU_TAG,
                            "togglePinFromSlidebar edge=${command.edge} pkg=${command.packageName} result=$res",
                        )
                    }

                    is MruRuntimeCommand.RefreshBootstrap -> {
                        val wasHydrated = engine.state.value.isHydrated
                        val refreshed = engine.refreshBootstrap()
                        if (!wasHydrated && refreshed.isHydrated) {
                            TriggerMruSyncCoordinator.start(
                                scope = scope,
                                mruEngine = engine,
                                triggerHub = runtimeHub,
                                isSessionValid = { instanceSessionId == sessionId },
                            )
                        }
                        Log.i(
                            MRU_TAG,
                            "refreshBootstrap hydrated=${refreshed.isHydrated} mruCount=${refreshed.mruHistory.size}",
                        )
                    }
                }
            }
        }
        refreshOverlayEnvironment()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null) return
        val eventType = event.eventType
        val eventPackageName = event.packageName?.toString()
        coordinator.onEvent(
            eventType = eventType,
            eventPackageName = eventPackageName,
        )

        if (eventType != WindowSnapshotAnalyzer.TYPE_WINDOW_STATE_CHANGED_EVENT &&
            eventType != WindowSnapshotAnalyzer.TYPE_WINDOWS_CHANGED_EVENT
        ) {
            return
        }

        val quickSearchActive = switcherCoordinator?.isQuickSearchOpen == true
        if (shouldIgnoreAccessibilityEventDuringQuickSearch(
                isQuickSearchOpen = quickSearchActive,
                eventType = eventType,
                eventPackageName = eventPackageName,
                ownPackageName = resolvedOwnPackage,
                knownImePackages = knownNonAppPackages,
            )
        ) {
            return
        }

        val observedWindows = snapshotWindows()
        val eventUptimeMs = SystemClock.uptimeMillis()
        if (eventType == WindowSnapshotAnalyzer.TYPE_WINDOW_STATE_CHANGED_EVENT) {
            val pkg = eventPackageName?.trim().orEmpty()
            val windowId = event.windowId
            if (windowId >= 0 && pkg.isNotEmpty() && pkg != resolvedOwnPackage) {
                var matchKind: WindowKind? = null
                for (i in 0 until observedWindows.size) {
                    if (observedWindows[i].id == windowId) {
                        matchKind = observedWindows[i].kind
                        break
                    }
                }
                if (matchKind == WindowKind.INPUT_METHOD && sessionObservedImePackages.add(pkg)) {
                    refreshKnownNonAppPackages()
                }
            }
            val homePkgs = cachedHomePackages
            val nonAppPkgs = knownNonAppPackages
            val eventClassName = event.className?.toString()
            val outcome = foregroundCoordinator.onWindowStateChanged(
                eventType = eventType,
                eventWindowId = windowId,
                eventPackageName = eventPackageName,
                windows = observedWindows,
                knownNonAppPackages = nonAppPkgs,
                ownPackageName = resolvedOwnPackage,
                knownValidForegroundPackages = cachedValidForegroundPackages,
                homePackages = homePkgs,
                nowUptimeMs = eventUptimeMs,
                eventClassName = eventClassName,
                uniqueProfileUserIdResolver = { candidatePkg -> cachedUniqueProfileUserIds[candidatePkg] },
                uniqueInstalledWebApkResolver = { cachedUniqueInstalledWebApk },
                knownValidForegroundApps = cachedValidForegroundApps,
                dualSecondaryProfileUserIdResolver = { candidatePkg -> cachedDualSecondaryProfileUserIds[candidatePkg] },
                wallClockEpochMs = mruEngine?.nowEpochMs() ?: System.currentTimeMillis(),
                allowPrivilegedMultiSecondaryChain =
                    shizukuController?.capabilityState is PrivilegedCapabilityState.ShizukuReady,
            )
            val activeTracer = sessionDebugTracer
            if (activeTracer != null && activeTracer.isEnabled) {
                val prevTrace = outcome.prevForeground?.let { prev ->
                    if (outcome.prevUserId > 0) "$prev@u${outcome.prevUserId}" else prev
                }
                val nextTrace = outcome.packageName?.let { next ->
                    if (outcome.userId > 0) "$next@u${outcome.userId}" else next
                }
                activeTracer.recordWinEvent(
                    eventPackageName = eventPackageName,
                    eventWindowId = windowId,
                    matchedWindowKind = outcome.matchedWindowKind,
                    prevForeground = prevTrace,
                    nextForeground = nextTrace,
                    reason = outcome.reason,
                    eventClassName = eventClassName,
                )
            }
            if (outcome.shouldNotifyHomeState) {
                val fgPkg = outcome.packageName
                shizukuController?.notifyForegroundIsHome(
                    isHome = fgPkg != null && fgPkg in homePkgs,
                    uptimeMs = eventUptimeMs,
                )
            }
            if (outcome.shouldPropagateToMru) {
                mruEngine?.enqueueWindowStateChanged(
                    eventType = eventType,
                    eventWindowId = windowId,
                    eventPackageName = outcome.packageName ?: eventPackageName,
                    eventClassName = eventClassName,
                    observedWindows = observedWindows,
                    dynamicImePackages = nonAppPkgs,
                    eventUserId = outcome.userId,
                    provisionalChainId = outcome.dualProfileChainId,
                )
            }
            if (outcome.shouldClearExternalForegroundInMru &&
                shouldEnqueueMruUnknownExternalForeground(mruEngine, allowWhenUnhydrated = true)
            ) {
                mruEngine?.enqueueUnknownExternalForeground()
            }
            if (outcome.enteredOwnOrHome) {
                shizukuController?.invalidateRunningTasksCache()
            }
            val ctrl = shizukuController
            if (outcome.requiresAsyncWebApkRefresh) {
                ctrl?.invalidateRunningTasksCache()
                if (ctrl != null && ctrl.capabilityState is PrivilegedCapabilityState.ShizukuReady) {
                    privilegedRefreshFlow?.tryEmit(Unit)
                }
                val engineRef = mruEngine
                val activeScope = serviceScope
                val capturedSessionId = instanceSessionId
                val expectedWinId = outcome.deferredWebApkWindowId
                val expectedEpoch = outcome.deferredWebApkEpoch
                if (engineRef != null && activeScope != null && capturedSessionId != 0L) {
                    activeScope.launch(Dispatchers.IO) {
                        if (instanceSessionId != capturedSessionId) return@launch
                        val recentWebApk = engineRef.resolveRecentWebApkFromUsageStats()
                        if (recentWebApk != null && instanceSessionId == capturedSessionId) {
                            val resolved = foregroundCoordinator.onExternalWebApkResolved(
                                webApkApp = recentWebApk,
                                nowUptimeMs = SystemClock.uptimeMillis(),
                                expectedWindowId = expectedWinId,
                                expectedEpoch = expectedEpoch,
                            )
                            if (resolved != null) {
                                engineRef.enqueueWindowStateChanged(
                                    eventType = WindowSnapshotAnalyzer.TYPE_WINDOW_STATE_CHANGED_EVENT,
                                    eventWindowId = expectedWinId,
                                    eventPackageName = resolved.packageName,
                                    observedWindows = latestObservedWindows,
                                    dynamicImePackages = nonAppPkgs,
                                    eventUserId = resolved.userId,
                                )
                                sessionMainHandler?.post {
                                    if (instanceSessionId == capturedSessionId) {
                                        refreshOverlayEnvironment()
                                    }
                                }
                            }
                        }
                    }
                }
            } else if (outcome.requiresDualProfileDisambiguation) {
                ctrl?.invalidateRunningTasksCache()
                if (ctrl != null && ctrl.capabilityState is PrivilegedCapabilityState.ShizukuReady) {
                    privilegedRefreshFlow?.tryEmit(Unit)
                } else {
                    val engineRef = mruEngine
                    val activeScope = serviceScope
                    val capturedSessionId = instanceSessionId
                    val targetPkg = outcome.packageName
                    val secondaryUid = outcome.dualProfileSecondaryUserId
                    val expectedWinId = outcome.dualProfileTargetWindowId
                    val expectedEpoch = outcome.dualProfileEpoch
                    val isStartingWin = outcome.isDualProfileStartingWindow
                    val transitionStartedMs = outcome.dualProfileTransitionStartedEpochMs
                    if (engineRef != null &&
                        activeScope != null &&
                        capturedSessionId != 0L &&
                        !targetPkg.isNullOrBlank() &&
                        secondaryUid > 0
                    ) {
                        val prevFgApp = safeProfileKeyOrNull(outcome.prevForeground, outcome.prevUserId)
                        activeScope.launch(Dispatchers.IO) {
                            runDualProfileUsageStatsDisambiguation(
                                foregroundCoordinator = foregroundCoordinator,
                                mruEngine = engineRef,
                                packageName = targetPkg,
                                secondaryUserId = secondaryUid,
                                expectedWindowId = expectedWinId,
                                expectedEpoch = expectedEpoch,
                                isStartingWindow = isStartingWin,
                                transitionStartedEpochMs = transitionStartedMs,
                                prevForegroundApp = prevFgApp,
                                isSessionValid = { instanceSessionId == capturedSessionId },
                                windowsProvider = { latestObservedWindows },
                                screenBoundsProvider = { lastObservedScreenBounds },
                                uptimeMsProvider = { SystemClock.uptimeMillis() },
                                onResolvedUiRefresh = {
                                    sessionMainHandler?.post {
                                        if (instanceSessionId == capturedSessionId) {
                                            refreshOverlayEnvironment()
                                        }
                                    }
                                },
                            )
                        }
                    }
                }
            } else {
                dispatchNonDeferred4bRefresh(
                    outcome = outcome,
                    multiProfilePackages = cachedMultiProfilePackages,
                    isShizukuReady = ctrl?.capabilityState is PrivilegedCapabilityState.ShizukuReady,
                    isCacheExpired = { ctrl?.isRunningTasksCacheExpired() == true },
                    invalidateCache = { ctrl?.invalidateRunningTasksCache() },
                    emitRefresh = { privilegedRefreshFlow?.tryEmit(Unit) },
                )
            }
        } else {
            if (!quickSearchActive) {
                reconcileActiveWindowAndSyncMru(
                    observedWindows = observedWindows,
                    nowUptimeMs = eventUptimeMs,
                    emitRefreshIfCacheExpired = true,
                )
            }
        }

        refreshOverlayEnvironment(preloadedWindows = observedWindows)
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        refreshKnownNonAppPackages()
        refreshHomePackagesCache()
        activeWindowRenderer?.onConfigurationChanged()
        refreshOverlayEnvironment()
        val activeSession = instanceSessionId
        val repo = iconPackRepository
        if (activeSession != 0L && repo != null) {
            serviceScope?.launch {
                if (instanceSessionId == activeSession) {
                    repo.refreshSystemThemePalette()
                }
            }
        }
    }

    override fun onInterrupt() {
        // Intentional no-op: interruption affects feedback only, not session lifecycle.
    }

    override fun onUnbind(intent: Intent?): Boolean {
        coordinator.onDisconnected()
        teardownTriggerSession(restoreSystemBackOnDisconnect = true)
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        coordinator.onDisconnected()
        teardownTriggerSession(restoreSystemBackOnDisconnect = true)
        super.onDestroy()
    }

    private fun registerLauncherAppsCallback(
        scope: CoroutineScope,
        engine: MruEngine,
        iconRepo: IconPackRepository<Bitmap>,
        sessionId: Long,
    ) {
        val launcherApps = runCatching { getSystemService(LauncherApps::class.java) }.getOrNull() ?: return
        val callback = object : LauncherApps.Callback() {
            override fun onPackageRemoved(packageName: String, user: UserHandle) {
                if (instanceSessionId == sessionId) {
                    val uid = AndroidUserHandleBridge.extractUserId(user)
                    val trimmed = packageName.trim()
                    if (trimmed.isNotEmpty() && !trimmed.contains('@') && trimmed.none(Char::isWhitespace)) {
                        val removedKey = AppProfileKey(trimmed, uid)
                        foregroundCoordinator.onAppsInvalidated(removedKey)
                        splitVisibleAppsTracker.onAppsInvalidated(removedKey)
                    }
                    refreshHomePackagesCache()
                    val retainOverrides = engine.state.value.launchableApps.any {
                        it.packageName == trimmed && it.userId != uid
                    }
                    scope.launch {
                        engine.onPackageRemoved(packageName, uid)
                        iconRepo.onPackageRemoved(packageName, uid, retainOverrides)
                    }
                }
            }

            override fun onPackageAdded(packageName: String, user: UserHandle) {
                if (instanceSessionId == sessionId) {
                    val uid = AndroidUserHandleBridge.extractUserId(user)
                    refreshHomePackagesCache()
                    scope.launch {
                        engine.onPackageAdded(packageName, uid)
                        iconRepo.onPackageAdded(packageName, uid)
                    }
                }
            }

            override fun onPackageChanged(packageName: String, user: UserHandle) {
                if (instanceSessionId == sessionId) {
                    val uid = AndroidUserHandleBridge.extractUserId(user)
                    refreshHomePackagesCache()
                    scope.launch {
                        engine.onPackageChanged(packageName, uid)
                        iconRepo.onPackageChanged(packageName, uid)
                    }
                }
            }

            override fun onPackagesAvailable(
                packageNames: Array<out String>,
                user: UserHandle,
                replacing: Boolean,
            ) {
                if (instanceSessionId == sessionId) {
                    val uid = AndroidUserHandleBridge.extractUserId(user)
                    refreshHomePackagesCache()
                    val list = packageNames.toList()
                    scope.launch {
                        engine.onPackagesAvailable(list, replacing, uid)
                        iconRepo.onPackagesAvailable(list, replacing, uid)
                    }
                }
            }

            override fun onPackagesUnavailable(
                packageNames: Array<out String>,
                user: UserHandle,
                replacing: Boolean,
            ) {
                if (instanceSessionId == sessionId) {
                    val uid = AndroidUserHandleBridge.extractUserId(user)
                    val list = packageNames.toList()
                    if (!replacing) {
                        val keys = list.mapNotNull { raw ->
                            val trimmed = raw.trim()
                            if (trimmed.isNotEmpty() && !trimmed.contains('@') && trimmed.none(Char::isWhitespace)) {
                                AppProfileKey(trimmed, uid)
                            } else {
                                null
                            }
                        }
                        if (keys.isNotEmpty()) {
                            foregroundCoordinator.onAppsInvalidated(*keys.toTypedArray())
                            splitVisibleAppsTracker.onAppsInvalidated(*keys.toTypedArray())
                        }
                    }
                    refreshHomePackagesCache()
                    val removedSet = list.mapTo(HashSet()) { it.trim() }
                    val retainOverrides = !replacing && engine.state.value.launchableApps.any {
                        it.packageName in removedSet && it.userId != uid
                    }
                    scope.launch {
                        engine.onPackagesUnavailable(list, replacing, uid)
                        iconRepo.onPackagesUnavailable(list, replacing, uid, retainOverrides)
                    }
                }
            }
        }
        val registered = runCatching {
            launcherApps.registerCallback(callback, Handler(Looper.getMainLooper()))
        }.isSuccess
        if (registered) {
            registeredLauncherApps = launcherApps
            launcherAppsCallback = callback
        }
    }

    private fun refreshHomePackagesCache() {
        cachedHomePackages = runCatching {
            AndroidHomePackageResolver(applicationContext, resolvedOwnPackage).queryHomePackages()
        }.getOrDefault(emptySet())
        rebuildValidForegroundPackagesCache(mruEngine?.state?.value)
    }

    private fun rebuildValidForegroundPackagesCache(snapshot: MruRuntimeSnapshot?) {
        if (snapshot == null || !snapshot.isHydrated || snapshot.launchableApps.isEmpty()) {
            cachedValidForegroundPackages = null
            cachedValidForegroundApps = null
            cachedUniqueProfileUserIds = emptyMap()
            cachedDualSecondaryProfileUserIds = emptyMap()
            cachedMultiProfilePackages = emptySet()
            cachedUniqueInstalledWebApk = null
            return
        }
        val combined = LinkedHashSet<String>(snapshot.launchableApps.size + cachedHomePackages.size)
        val combinedApps = LinkedHashSet<AppProfileKey>(snapshot.launchableApps.size + cachedHomePackages.size)
        val userIdsByPackage = HashMap<String, MutableSet<Int>>(snapshot.launchableApps.size)
        var singleWebApk: AppProfileKey? = null
        var webApkCount = 0
        for (app in snapshot.launchableApps) {
            val pkg = app.packageName.trim()
            if (pkg.isNotEmpty() && pkg != resolvedOwnPackage) {
                combined.add(pkg)
                if (!pkg.contains('@') && pkg.none(Char::isWhitespace) && app.userId >= 0) {
                    combinedApps.add(AppProfileKey(pkg, app.userId))
                }
                userIdsByPackage.getOrPut(pkg) { HashSet(2) }.add(app.userId)
                if (WebApkIdentityResolver.isWebApkPackage(pkg) && !pkg.contains('@') && pkg.none(Char::isWhitespace)) {
                    val key = AppProfileKey(pkg, app.userId)
                    if (webApkCount == 0) {
                        singleWebApk = key
                        webApkCount = 1
                    } else if (singleWebApk != key) {
                        webApkCount++
                        singleWebApk = null
                    }
                }
            }
        }
        for (home in cachedHomePackages) {
            val pkg = home.trim()
            if (pkg.isNotEmpty() && pkg != resolvedOwnPackage) {
                combined.add(pkg)
                if (!pkg.contains('@') && pkg.none(Char::isWhitespace)) {
                    combinedApps.add(AppProfileKey(pkg, AppProfileKey.PERSONAL_USER_ID))
                }
            }
        }
        cachedValidForegroundPackages = if (combined.isEmpty()) {
            null
        } else {
            java.util.Set.copyOf(combined)
        }
        cachedValidForegroundApps = if (combinedApps.isEmpty()) {
            null
        } else {
            java.util.Set.copyOf(combinedApps)
        }
        val uniqueProfiles = HashMap<String, Int>(userIdsByPackage.size)
        val dualSecondaries = HashMap<String, Int>(userIdsByPackage.size)
        val multiProfilePkgs = LinkedHashSet<String>()
        for ((pkg, uids) in userIdsByPackage) {
            if (uids.size == 1) {
                uniqueProfiles[pkg] = uids.first()
            } else if (uids.size >= 2) {
                multiProfilePkgs.add(pkg)
                if (uids.size == 2 &&
                    AppProfileKey.PERSONAL_USER_ID in uids &&
                    !WebApkIdentityResolver.isWebApkPackage(pkg)
                ) {
                    val secondaryUid = uids.firstOrNull { it != AppProfileKey.PERSONAL_USER_ID }
                    if (secondaryUid != null && secondaryUid > 0) {
                        dualSecondaries[pkg] = secondaryUid
                    }
                }
            }
        }
        cachedUniqueProfileUserIds = if (uniqueProfiles.isEmpty()) {
            emptyMap()
        } else {
            java.util.Map.copyOf(uniqueProfiles)
        }
        cachedDualSecondaryProfileUserIds = if (dualSecondaries.isEmpty()) {
            emptyMap()
        } else {
            java.util.Map.copyOf(dualSecondaries)
        }
        cachedMultiProfilePackages = if (multiProfilePkgs.isEmpty()) {
            emptySet()
        } else {
            java.util.Set.copyOf(multiProfilePkgs)
        }
        cachedUniqueInstalledWebApk = if (webApkCount == 1) singleWebApk else null
    }

    private fun refreshKnownNonAppPackages() {
        val imm = runCatching { getSystemService(InputMethodManager::class.java) }.getOrNull()
        val enabledImePackages = runCatching {
            imm?.enabledInputMethodList
                ?.mapNotNull { info ->
                    info.packageName?.trim()?.takeIf { it.isNotEmpty() && it != resolvedOwnPackage }
                }
                .orEmpty()
        }.getOrDefault(emptyList())

        val installedImePackages = runCatching {
            imm?.inputMethodList
                ?.mapNotNull { info ->
                    info.packageName?.trim()?.takeIf { it.isNotEmpty() && it != resolvedOwnPackage }
                }
                .orEmpty()
        }.getOrDefault(emptyList())

        val defaultImePackage = runCatching {
            val flattened = Settings.Secure.getString(
                contentResolver,
                Settings.Secure.DEFAULT_INPUT_METHOD,
            )
            ImePackageExtractor.extractPackageFromComponent(flattened)
                ?.takeIf { it != resolvedOwnPackage }
        }.getOrNull()

        val combined = LinkedHashSet<String>(
            WindowSnapshotAnalyzer.DEFAULT_NON_APP_PACKAGES.size +
                enabledImePackages.size +
                installedImePackages.size +
                sessionObservedImePackages.size + 1,
        )
        combined.addAll(WindowSnapshotAnalyzer.DEFAULT_NON_APP_PACKAGES)
        combined.addAll(enabledImePackages)
        combined.addAll(installedImePackages)
        if (defaultImePackage != null) {
            combined.add(defaultImePackage)
        }
        synchronized(sessionObservedImePackages) {
            combined.addAll(sessionObservedImePackages)
        }
        knownNonAppPackages = java.util.Set.copyOf(combined)
    }

    private fun reconcileActiveWindowAndSyncMru(
        observedWindows: List<ObservedWindow>,
        nowUptimeMs: Long,
        emitRefreshIfCacheExpired: Boolean,
    ) {
        val homePkgs = cachedHomePackages
        val nonAppPkgs = knownNonAppPackages
        val outcome = foregroundCoordinator.reconcileFromObservedWindows(
            windows = observedWindows,
            nowUptimeMs = nowUptimeMs,
            ownPackageName = resolvedOwnPackage,
            homePackages = homePkgs,
            knownNonAppPackages = nonAppPkgs,
            knownValidForegroundPackages = cachedValidForegroundPackages,
            knownValidForegroundApps = cachedValidForegroundApps,
        )
        if (outcome != null) {
            val activeTracer = sessionDebugTracer
            if (activeTracer != null && activeTracer.isEnabled) {
                val prevTrace = outcome.prevForeground?.let { prev ->
                    if (outcome.prevUserId > 0) "$prev@u${outcome.prevUserId}" else prev
                }
                val nextTrace = if (outcome.userId > 0) {
                    "${outcome.nextForeground}@u${outcome.userId}"
                } else {
                    outcome.nextForeground
                }
                activeTracer.recordWinEvent(
                    eventPackageName = outcome.nextForeground,
                    eventWindowId = outcome.windowId,
                    matchedWindowKind = WindowKind.APPLICATION,
                    prevForeground = prevTrace,
                    nextForeground = nextTrace,
                    reason = WindowSnapshotAnalyzer.REASON_RECONCILED_ACTIVE_WINDOW,
                )
            }
            shizukuController?.notifyForegroundIsHome(
                isHome = outcome.nextForeground in homePkgs,
                uptimeMs = nowUptimeMs,
            )
            if (outcome.enteredOwnOrHome) {
                shizukuController?.invalidateRunningTasksCache()
            }
            if (outcome.nextForeground != resolvedOwnPackage) {
                mruEngine?.enqueueWindowStateChanged(
                    eventType = WindowSnapshotAnalyzer.TYPE_WINDOW_STATE_CHANGED_EVENT,
                    eventWindowId = outcome.windowId,
                    eventPackageName = outcome.nextForeground,
                    observedWindows = observedWindows,
                    dynamicImePackages = nonAppPkgs,
                    eventUserId = outcome.userId,
                )
            }
        } else if (foregroundCoordinator.state.activeUnresolvedWebApkHostWindowId >= 0 &&
            shouldEnqueueMruUnknownExternalForeground(mruEngine, allowWhenUnhydrated = false)
        ) {
            mruEngine?.enqueueUnknownExternalForeground()
        }
        if (emitRefreshIfCacheExpired) {
            val ctrl = shizukuController
            if (ctrl != null &&
                ctrl.capabilityState is PrivilegedCapabilityState.ShizukuReady &&
                ctrl.isRunningTasksCacheExpired()
            ) {
                privilegedRefreshFlow?.tryEmit(Unit)
            }
        }
    }

    private fun handleConfirmedLaunch(
        primaryPackage: String,
        secondaryPackage: String?,
        attemptStartedAtUptimeMs: Long,
        primaryUserId: Int = AppProfileKey.PERSONAL_USER_ID,
        secondaryUserId: Int = AppProfileKey.PERSONAL_USER_ID,
        originForegroundApp: AppProfileKey? = null,
        isConfirmedSplitEntry: Boolean = false,
    ) {
        val preConfirmFg = foregroundCoordinator.state.currentForegroundApp
        val prevUidBeforeConfirm = foregroundCoordinator.state.currentForegroundUserId
        val outcome = foregroundCoordinator.onLaunchConfirmed(
            primaryPackage = primaryPackage,
            secondaryPackage = secondaryPackage,
            launchStartedAtUptimeMs = attemptStartedAtUptimeMs,
            confirmedAtUptimeMs = SystemClock.uptimeMillis(),
            currentWindows = latestObservedWindows,
            ownPackageName = resolvedOwnPackage,
            primaryUserId = primaryUserId,
            secondaryUserId = secondaryUserId,
        )
        val launchConfirmedMs = outcome?.confirmedAtUptimeMs ?: SystemClock.uptimeMillis()
        val targetApp = safeProfileKeyOrNull(primaryPackage, primaryUserId)
        val windowsNow = latestObservedWindows
        val boundsNow = cachedScreenBoundsOrRead()
        if (secondaryPackage == null && !isConfirmedSplitEntry && targetApp != null) {
            val isSplitActive = WindowSnapshotAnalyzer.isSplitScreenMultiWindowActive(boundsNow, windowsNow)
            val replacedOrigin = originForegroundApp?.takeIf {
                it != targetApp && it.packageName != resolvedOwnPackage && it.packageName !in cachedHomePackages
            } ?: preConfirmFg?.takeIf {
                it != targetApp && it.packageName != resolvedOwnPackage && it.packageName !in cachedHomePackages
            }
            splitVisibleAppsTracker.onSingleAppLaunchedInContext(
                target = targetApp,
                replacedOrigin = replacedOrigin,
                isSplitScreenActive = isSplitActive,
                nowUptimeMs = launchConfirmedMs,
            )
            syncVisibleSplitAppsWithMru(
                screenBounds = boundsNow,
                windowsList = windowsNow,
                nowUptimeMs = launchConfirmedMs,
                effectiveForegroundOverride = targetApp,
            )
        } else if (secondaryPackage != null) {
            syncVisibleSplitAppsWithMru(
                screenBounds = boundsNow,
                windowsList = windowsNow,
                nowUptimeMs = launchConfirmedMs,
            )
        }
        if (outcome != null) {
            val activeTracer = sessionDebugTracer
            if (activeTracer != null && activeTracer.isEnabled) {
                val prevTrace = outcome.prevForeground?.let { prev ->
                    if (prevUidBeforeConfirm > 0) "$prev@u$prevUidBeforeConfirm" else prev
                }
                val nextTrace = if (outcome.effectiveTargetUserId > 0) {
                    "${outcome.effectiveTarget}@u${outcome.effectiveTargetUserId}"
                } else {
                    outcome.effectiveTarget
                }
                activeTracer.recordWinEvent(
                    eventPackageName = outcome.effectiveTarget,
                    eventWindowId = -1,
                    matchedWindowKind = null,
                    prevForeground = prevTrace,
                    nextForeground = nextTrace,
                    reason = WindowSnapshotAnalyzer.REASON_OPTIMISTIC_LAUNCH_COMMIT,
                )
            }
            shizukuController?.notifyForegroundIsHome(
                isHome = false,
                uptimeMs = outcome.confirmedAtUptimeMs,
            )
            val nonAppPkgs = knownNonAppPackages
            if (outcome.mruPrimaryPackage != null) {
                mruEngine?.enqueueWindowStateChanged(
                    eventType = WindowSnapshotAnalyzer.TYPE_WINDOW_STATE_CHANGED_EVENT,
                    eventWindowId = -1,
                    eventPackageName = outcome.mruPrimaryPackage,
                    observedWindows = emptyList(),
                    dynamicImePackages = nonAppPkgs,
                    eventUserId = outcome.mruPrimaryUserId,
                )
            }
            if (outcome.mruSecondaryPackage != null) {
                mruEngine?.enqueueWindowStateChanged(
                    eventType = WindowSnapshotAnalyzer.TYPE_WINDOW_STATE_CHANGED_EVENT,
                    eventWindowId = -1,
                    eventPackageName = outcome.mruSecondaryPackage,
                    observedWindows = emptyList(),
                    dynamicImePackages = nonAppPkgs,
                    eventUserId = outcome.mruSecondaryUserId,
                )
            }
        }
        val ctrl = shizukuController
        ctrl?.invalidateRunningTasksCache()
        if (ctrl != null && ctrl.capabilityState is PrivilegedCapabilityState.ShizukuReady) {
            privilegedRefreshFlow?.tryEmit(Unit)
        }
    }

    private fun handleGlobalHomeConfirmed(attemptStartedAtUptimeMs: Long) {
        splitVisibleAppsTracker.clear()
        lastDispatchedVisibleSplitApps = null
        val outcome = foregroundCoordinator.onGlobalHomeConfirmed(
            homePackage = cachedHomePackages.firstOrNull(),
            attemptStartedAtUptimeMs = attemptStartedAtUptimeMs,
            confirmedAtUptimeMs = SystemClock.uptimeMillis(),
            currentWindows = latestObservedWindows,
        )
        if (outcome != null) {
            val activeTracer = sessionDebugTracer
            if (activeTracer != null && activeTracer.isEnabled) {
                activeTracer.recordWinEvent(
                    eventPackageName = outcome.resolvedHomePackage ?: "HOME",
                    eventWindowId = -1,
                    matchedWindowKind = null,
                    prevForeground = outcome.prevForeground,
                    nextForeground = outcome.resolvedHomePackage,
                    reason = WindowSnapshotAnalyzer.REASON_OPTIMISTIC_HOME_COMMIT,
                )
            }
            shizukuController?.notifyForegroundIsHome(
                isHome = true,
                uptimeMs = outcome.confirmedAtUptimeMs,
            )
            mruEngine?.enqueueHomeForeground(outcome.resolvedHomePackage)
        }
        val ctrl = shizukuController
        ctrl?.invalidateRunningTasksCache()
        if (ctrl != null && ctrl.capabilityState is PrivilegedCapabilityState.ShizukuReady) {
            privilegedRefreshFlow?.tryEmit(Unit)
        }
    }

    private fun snapshotWindows(): List<ObservedWindow> {
        val rawWindows = runCatching { windows }.getOrNull()
        if (rawWindows == null || rawWindows.isEmpty()) {
            latestObservedWindows = emptyList()
            return emptyList()
        }

        val result = ArrayList<ObservedWindow>(rawWindows.size)
        for (windowInfo in rawWindows) {
            if (windowInfo == null) continue
            windowInfo.getBoundsInScreen(tempBoundsRect)
            if (tempBoundsRect.right < tempBoundsRect.left || tempBoundsRect.bottom < tempBoundsRect.top) {
                continue
            }
            val kind = when (windowInfo.type) {
                AccessibilityWindowInfo.TYPE_APPLICATION -> WindowKind.APPLICATION
                AccessibilityWindowInfo.TYPE_INPUT_METHOD -> WindowKind.INPUT_METHOD
                AccessibilityWindowInfo.TYPE_SYSTEM -> WindowKind.SYSTEM
                AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY -> WindowKind.ACCESSIBILITY_OVERLAY
                else -> WindowKind.OTHER
            }
            result += ObservedWindow(
                id = windowInfo.id,
                kind = kind,
                bounds = ScreenRect(
                    left = tempBoundsRect.left,
                    top = tempBoundsRect.top,
                    right = tempBoundsRect.right,
                    bottom = tempBoundsRect.bottom,
                ),
                layer = windowInfo.layer,
                isActive = windowInfo.isActive,
                isInPictureInPicture = windowInfo.isInPictureInPictureMode,
            )
        }
        val immutable = java.util.List.copyOf(result)
        latestObservedWindows = immutable
        return immutable
    }

    private fun readScreenBoundsAndStatusBarInset(): Pair<ScreenRect, Boolean?> {
        val wm = getSystemService(WindowManager::class.java)
        val metrics = runCatching { wm?.currentWindowMetrics }.getOrNull()
        if (metrics != null) {
            val b = metrics.bounds
            if (b.right > b.left && b.bottom > b.top) {
                val statusVisible = runCatching {
                    metrics.windowInsets.isVisible(WindowInsets.Type.statusBars())
                }.getOrNull()
                return ScreenRect(b.left, b.top, b.right, b.bottom) to statusVisible
            }
        }
        val dm = resources.displayMetrics
        return if (dm.widthPixels > 0 && dm.heightPixels > 0) {
            ScreenRect(0, 0, dm.widthPixels, dm.heightPixels) to null
        } else {
            ScreenRect.EMPTY to null
        }
    }

    private fun cachedScreenBoundsOrRead(): ScreenRect =
        lastObservedScreenBounds.takeIf { !it.isEmpty } ?: readScreenBoundsAndStatusBarInset().first

    private fun shouldEnqueueMruUnknownExternalForeground(
        engine: MruEngine?,
        allowWhenUnhydrated: Boolean,
    ): Boolean {
        val snap = engine?.state?.value ?: return false
        if (!snap.isHydrated) return allowWhenUnhydrated
        val fg = snap.currentExternalForegroundPackage
        return !fg.isNullOrBlank() && !WebApkIdentityResolver.isWebApkPackage(fg)
    }

    private fun resolveEffectiveLiveForegroundApp(
        nowUptimeMs: Long = SystemClock.uptimeMillis(),
    ): AppProfileKey? = resolveServiceEffectiveLiveForegroundApp(
        fgState = foregroundCoordinator.state,
        shizukuSnap = shizukuController?.peekCachedRunningTasksSnapshot(),
        mruExternalForegroundApp = mruEngine?.state?.value?.currentExternalForegroundApp,
        observedWindows = latestObservedWindows,
        windowAppLookup = { winId -> foregroundCoordinator.peekTrackedWindowApp(winId) },
        ownPackageName = resolvedOwnPackage,
        knownNonAppPackages = knownNonAppPackages,
        nowUptimeMs = nowUptimeMs,
        shizukuWebApkHostFallback = foregroundCoordinator.isShizukuWebApkHostActive(),
        shizukuHostedStubFallback = foregroundCoordinator.isShizukuHostedStubActive(),
        shizukuExplicitHostOwnFallback = foregroundCoordinator.isShizukuExplicitHostOwnActive(),
    )

    private fun computeLiveVisibleSplitApps(
        screenBounds: ScreenRect,
        windowsList: List<ObservedWindow>,
        nowUptimeMs: Long = SystemClock.uptimeMillis(),
        effectiveForegroundOverride: AppProfileKey? = null,
    ): Set<AppProfileKey> = resolveServiceVisibleSplitApps(
        tracker = splitVisibleAppsTracker,
        foregroundCoordinator = foregroundCoordinator,
        screenBounds = screenBounds,
        windows = windowsList,
        effectiveForegroundApp = effectiveForegroundOverride ?: resolveEffectiveLiveForegroundApp(nowUptimeMs),
        shizukuVisibleApps = shizukuController?.peekCachedRunningTasksSnapshot()?.visibleApps.orEmpty(),
        ownPackageName = resolvedOwnPackage,
        homePackages = cachedHomePackages,
        knownNonAppPackages = knownNonAppPackages,
        knownValidForegroundPackages = cachedValidForegroundPackages,
        nowUptimeMs = nowUptimeMs,
    )

    private fun syncVisibleSplitAppsWithMru(
        screenBounds: ScreenRect,
        windowsList: List<ObservedWindow>,
        nowUptimeMs: Long = SystemClock.uptimeMillis(),
        effectiveForegroundOverride: AppProfileKey? = null,
    ) {
        val engine = mruEngine ?: return
        val scope = serviceScope ?: return
        val capturedSession = instanceSessionId
        if (capturedSession == 0L) return
        val visibleSplit = computeLiveVisibleSplitApps(
            screenBounds = screenBounds,
            windowsList = windowsList,
            nowUptimeMs = nowUptimeMs,
            effectiveForegroundOverride = effectiveForegroundOverride,
        )
        if (visibleSplit == engine.state.value.visibleSplitForegroundApps &&
            visibleSplit == lastDispatchedVisibleSplitApps
        ) {
            return
        }
        lastDispatchedVisibleSplitApps = visibleSplit
        scope.launch {
            if (instanceSessionId == capturedSession) {
                engine.updateVisibleSplitApps(visibleSplit)
            }
        }
    }

    private fun refreshOverlayEnvironment(preloadedWindows: List<ObservedWindow>? = null) {
        val activeCoordinator = overlayCoordinator ?: return
        val (screenBounds, statusBarInsetVisible) = readScreenBoundsAndStatusBarInset()
        lastObservedScreenBounds = screenBounds
        val density = resources.displayMetrics.density
        val windowsList = preloadedWindows ?: snapshotWindows()
        val fgState = foregroundCoordinator.state
        val env = WindowSnapshotAnalyzer.analyze(
            screenBounds = screenBounds,
            density = density,
            foregroundAppPackage = fgState.currentForegroundPackage,
            windows = windowsList,
            statusBarInsetVisible = statusBarInsetVisible,
            foregroundUserId = fgState.currentForegroundUserId,
        )
        syncVisibleSplitAppsWithMru(
            screenBounds = env.screenBounds,
            windowsList = windowsList,
        )
        val config = runtimeHub.configFlow.value
        val activeSwitcher = switcherCoordinator
        val isQuickSearchOpen = activeSwitcher?.isQuickSearchOpen == true
        activeSwitcher?.onEnvironmentChanged(
            screenBounds = env.screenBounds,
            suppressedByFullscreen = if (isQuickSearchOpen) {
                env.isFullscreen && config.autoHideInFullscreen && !env.isImeVisible
            } else {
                config.autoHideInFullscreen && env.isFullscreen
            },
        )
        activeCoordinator.evaluateAndApply(
            env = env,
            config = config,
        )
    }

    private fun openAppDetailsScreen(item: SwitcherItemModel) {
        val pkg = item.packageName.trim()
        if (pkg.isEmpty()) return
        val launcherApps = runCatching { getSystemService(LauncherApps::class.java) }.getOrNull()
        val targetHandle = AndroidUserHandleBridge.findUserHandle(applicationContext, item.userId)
        val component = run {
            val explicitAct = item.activityName?.trim()?.takeIf { it.isNotEmpty() }
            if (explicitAct != null) {
                ComponentName(pkg, explicitAct)
            } else if (launcherApps != null && targetHandle != null) {
                runCatching {
                    launcherApps.getActivityList(pkg, targetHandle).firstOrNull()?.componentName
                }.getOrNull()
            } else {
                null
            }
        }
        if (launcherApps != null && targetHandle != null && component != null) {
            val launched = runCatching {
                launcherApps.startAppDetailsActivity(component, targetHandle, null, null)
                true
            }.getOrDefault(false)
            if (launched) return
        }
        val fallbackIntent = Intent(
            Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
            Uri.fromParts("package", pkg, null),
        ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        runCatching { startActivity(fallbackIntent) }
            .onFailure { Log.w(TAG, "Failed opening app details for ${item.primaryProfileKey.toDiagnosticToken()}", it) }
    }

    private fun teardownTriggerSession(restoreSystemBackOnDisconnect: Boolean = false) {
        val closingId = instanceSessionId
        instanceSessionId = 0L
        foregroundCoordinator.clear()
        splitVisibleAppsTracker.clear()
        lastObservedScreenBounds = ScreenRect.EMPTY
        lastDispatchedVisibleSplitApps = null
        lastObservedShizukuVisibleApps = emptySet()
        latestObservedWindows = emptyList()
        cachedValidForegroundPackages = null
        cachedValidForegroundApps = null
        cachedUniqueProfileUserIds = emptyMap()
        cachedDualSecondaryProfileUserIds = emptyMap()
        cachedMultiProfilePackages = emptySet()
        cachedUniqueInstalledWebApk = null
        sessionMainHandler = null
        val scopeToCancel = serviceScope
        serviceScope = null
        val coordinatorToTeardown = overlayCoordinator
        overlayCoordinator = null
        val switcherToTeardown = switcherCoordinator
        switcherCoordinator = null
        val windowRendererToTeardown = activeWindowRenderer
        activeWindowRenderer = null
        edgeTriggerConfigRepo = null
        switcherConfigRepo = null
        val launcherAppsToUnregister = registeredLauncherApps
        val callbackToUnregister = launcherAppsCallback
        registeredLauncherApps = null
        launcherAppsCallback = null
        actionCoordinator = null
        val shizukuToTeardown = shizukuController
        shizukuController = null
        privilegedRefreshFlow = null
        sessionDebugTracer = null
        val channelToClose = actionChannel
        actionChannel = null
        mruEngine = null
        iconPackRepository = null

        try {
            channelToClose?.close()
            if (launcherAppsToUnregister != null && callbackToUnregister != null) {
                runCatching { launcherAppsToUnregister.unregisterCallback(callbackToUnregister) }
            }
            switcherToTeardown?.teardown()
            windowRendererToTeardown?.teardown()
            scopeToCancel?.cancel()
            coordinatorToTeardown?.teardown()
        } finally {
            runtimeHub.onSessionDisconnected(closingId)
            if (restoreSystemBackOnDisconnect &&
                shizukuToTeardown != null &&
                shizukuToTeardown.shouldAutoRestoreSystemBack()
            ) {
                SwitchrPrivilegedStoreProvider.restoreSystemBackBestEffortAsync()
            }
        }
    }

    companion object {
        private const val TAG = "SwitchrA11yService"
        private const val MRU_TAG = "SwitchrMru"
        private const val DEBUG_TAG = "SwitchrDebug"
        private const val DEFAULT_PACKAGE_NAME = "com.switchr.app"

        private val sessionCounter = AtomicLong(0L)
        private val mutableConnectionState = MutableStateFlow(ServiceConnectionState())
        val connectionState: StateFlow<ServiceConnectionState> = mutableConnectionState.asStateFlow()

        internal val runtimeHub = EdgeTriggerRuntimeHub(ownPackageName = DEFAULT_PACKAGE_NAME)
        val triggerConfig: StateFlow<EdgeTriggerConfig> = runtimeHub.configFlow.asStateFlow()
        val triggerPersistenceState: StateFlow<EdgeTriggerPersistenceSnapshot> = runtimeHub.persistenceFlow.asStateFlow()
        val triggerDiagnostics: StateFlow<EdgeTriggerDiagnosticsState> = runtimeHub.diagnosticsFlow.asStateFlow()

        internal val mruRuntimeHub = MruRuntimeHub()
        val mruState: StateFlow<MruRuntimeSnapshot> = mruRuntimeHub.stateFlow.asStateFlow()

        internal val iconPackRuntimeHub = IconPackRuntimeHub()
        val iconPackState: StateFlow<IconPackRuntimeSnapshot> = iconPackRuntimeHub.stateFlow.asStateFlow()

        internal val debugTraceHub = DebugTraceHub()
        val debugTraceState: StateFlow<DebugTraceSnapshot> = debugTraceHub.stateFlow

        internal val switcherRuntimeHub = SwitcherRuntimeHub(
            onConfigChanged = { cfg -> debugTraceHub.setEnabled(cfg.debugTracingEnabled) },
        )
        val switcherConfig: StateFlow<SwitcherConfig> = switcherRuntimeHub.configFlow.asStateFlow()
        val switcherTelemetry: StateFlow<SwitcherTelemetryState> = switcherRuntimeHub.telemetryFlow.asStateFlow()
        val privilegedCapabilityState: StateFlow<PrivilegedCapabilityState> =
            switcherRuntimeHub.privilegedCapabilityFlow.asStateFlow()
        val shizukuDiagnosticsState: StateFlow<ShizukuDiagnosticsSnapshot> =
            switcherRuntimeHub.shizukuDiagnosticsFlow.asStateFlow()

        fun dispatchMruCommand(command: MruRuntimeCommand): Boolean =
            mruRuntimeHub.tryDispatch(command)

        fun resetSwitcherTelemetry() {
            switcherRuntimeHub.resetTelemetryCounts()
        }

        fun updateTriggerConfig(transform: (EdgeTriggerConfig) -> EdgeTriggerConfig) {
            runtimeHub.updateConfig(transform)
        }

        fun resetTriggerConfig() {
            runtimeHub.resetConfig()
        }

        fun resetSwipeTelemetry() {
            runtimeHub.resetSwipeTelemetry()
        }

        fun clearDebugTrace() {
            debugTraceHub.clear()
        }
    }
}

internal fun normalizeTier1ExternalForeground(
    currentForegroundPackage: String?,
    knownNonAppPackages: Set<String>,
): String? = currentForegroundPackage?.trim()?.takeIf { pkg ->
    pkg.isNotEmpty() &&
        pkg != WindowSnapshotAnalyzer.SYSTEM_UI_PACKAGE &&
        pkg !in knownNonAppPackages
}

internal fun normalizeTier1ExternalForegroundApp(
    currentForegroundApp: AppProfileKey?,
    knownNonAppPackages: Set<String>,
): AppProfileKey? = currentForegroundApp?.takeIf { app ->
    app.packageName != WindowSnapshotAnalyzer.SYSTEM_UI_PACKAGE &&
        app.packageName !in knownNonAppPackages
}

internal fun normalizeTier2ShizukuForeground(
    shizukuTopTaskPackage: String?,
    ownPackageName: String,
    knownNonAppPackages: Set<String>,
): String? {
    val normalizedOwn = ownPackageName.trim()
    return shizukuTopTaskPackage?.trim()?.takeIf { pkg ->
        pkg.isNotEmpty() &&
            pkg != normalizedOwn &&
            pkg != WindowSnapshotAnalyzer.SYSTEM_UI_PACKAGE &&
            pkg !in knownNonAppPackages
    }
}

internal fun normalizeTier2ShizukuForegroundApp(
    shizukuTopTaskApp: AppProfileKey?,
    ownPackageName: String,
    knownNonAppPackages: Set<String>,
): AppProfileKey? {
    val normalizedOwn = ownPackageName.trim()
    return shizukuTopTaskApp?.takeIf { app ->
        app.packageName != normalizedOwn &&
            app.packageName != WindowSnapshotAnalyzer.SYSTEM_UI_PACKAGE &&
            app.packageName !in knownNonAppPackages
    }
}

private fun safeProfileKeyOrNull(packageName: String?, userId: Int): AppProfileKey? {
    if (userId < 0) return null
    val trimmed = packageName?.trim()?.takeIf { it.isNotEmpty() } ?: return null
    if (trimmed.contains('@') || trimmed.any(Char::isWhitespace)) return null
    return AppProfileKey(trimmed, userId)
}

internal fun resolveLiveExternalForegroundPackage(
    currentForegroundPackage: String?,
    shizukuTopTaskPackage: String?,
    mruExternalForegroundPackage: String?,
    ownPackageName: String,
    knownNonAppPackages: Set<String>,
    tier1UpdatedAtUptimeMs: Long = 0L,
    shizukuCapturedAtUptimeMs: Long = 0L,
    shizukuTopTaskIsVisible: Boolean = true,
    pendingLaunch: PendingLaunchState? = null,
    nowUptimeMs: Long = 0L,
    pendingLaunchTtlMs: Long = ForegroundResolutionCoordinator.DEFAULT_PENDING_LAUNCH_TTL_MS,
    tier1IsConfirmedHomeWithoutPackage: Boolean = false,
): String? = resolveLiveExternalForegroundApp(
    currentForegroundApp = safeProfileKeyOrNull(currentForegroundPackage, AppProfileKey.PERSONAL_USER_ID),
    shizukuTopTaskApp = safeProfileKeyOrNull(shizukuTopTaskPackage, AppProfileKey.PERSONAL_USER_ID),
    mruExternalForegroundApp = safeProfileKeyOrNull(mruExternalForegroundPackage, AppProfileKey.PERSONAL_USER_ID),
    ownPackageName = ownPackageName,
    knownNonAppPackages = knownNonAppPackages,
    tier1UpdatedAtUptimeMs = tier1UpdatedAtUptimeMs,
    shizukuCapturedAtUptimeMs = shizukuCapturedAtUptimeMs,
    shizukuTopTaskIsVisible = shizukuTopTaskIsVisible,
    pendingLaunch = pendingLaunch,
    nowUptimeMs = nowUptimeMs,
    pendingLaunchTtlMs = pendingLaunchTtlMs,
    tier1IsConfirmedHomeWithoutPackage = tier1IsConfirmedHomeWithoutPackage,
)?.packageName

internal fun isServiceLiveOriginUnresolvedExternalApp(
    fgState: ForegroundCoordinatorState,
    shizukuSnap: RunningTasksSnapshot?,
    ownPackageName: String,
    knownNonAppPackages: Set<String>,
): Boolean {
    val tier2App = if (shizukuSnap != null && shizukuSnap.isTopTaskVisible) {
        normalizeTier2ShizukuForegroundApp(
            shizukuTopTaskApp = shizukuSnap.topTaskApp,
            ownPackageName = ownPackageName,
            knownNonAppPackages = knownNonAppPackages,
        )
    } else {
        null
    }
    val tier2ValidNonChrome = tier2App != null &&
        tier2App.packageName != WebApkIdentityResolver.CHROME_PACKAGE &&
        (shizukuSnap?.capturedAtUptimeMs ?: 0L) >= fgState.tier1UpdatedAtUptimeMs
    return fgState.currentForegroundPackage == null &&
        !fgState.isConfirmedHomeWithoutPackage &&
        fgState.activeUnresolvedWebApkHostWindowId >= 0 &&
        !tier2ValidNonChrome
}

internal fun resolveServiceEffectiveLiveForegroundApp(
    fgState: ForegroundCoordinatorState,
    shizukuSnap: RunningTasksSnapshot?,
    mruExternalForegroundApp: AppProfileKey?,
    observedWindows: List<ObservedWindow>,
    windowAppLookup: (Int) -> AppProfileKey?,
    ownPackageName: String,
    knownNonAppPackages: Set<String>,
    nowUptimeMs: Long,
    shizukuWebApkHostFallback: Boolean = false,
    shizukuHostedStubFallback: Boolean = false,
    shizukuExplicitHostOwnFallback: Boolean = false,
): AppProfileKey? {
    val fgApp = fgState.currentForegroundApp
    var tier1TrackedWebApkWindowPresent = false
    var tier1TrackedHostedWindowPresent = false
    if (fgApp != null) {
        val isWebApk = WebApkIdentityResolver.isWebApkPackage(fgApp.packageName)
        val isHostedStub = HostedAppIdentityResolver.isKnownStubPackage(fgApp.packageName)
        if (isWebApk || isHostedStub) {
            for (i in 0 until observedWindows.size) {
                val win = observedWindows[i]
                if (win.kind == WindowKind.APPLICATION) {
                    val trackedApp = windowAppLookup(win.id)
                    if (isWebApk && trackedApp?.packageName == fgApp.packageName) {
                        tier1TrackedWebApkWindowPresent = true
                        break
                    }
                    if (isHostedStub && trackedApp == fgApp) {
                        tier1TrackedHostedWindowPresent = true
                        break
                    }
                }
            }
        }
    }
    val tier1UnresolvedWebApkWindowActive =
        fgApp == null && fgState.activeUnresolvedWebApkHostWindowId >= 0
    return resolveLiveExternalForegroundApp(
        currentForegroundApp = fgApp,
        shizukuTopTaskApp = shizukuSnap?.topTaskApp,
        mruExternalForegroundApp = mruExternalForegroundApp,
        ownPackageName = ownPackageName,
        knownNonAppPackages = knownNonAppPackages,
        tier1UpdatedAtUptimeMs = fgState.tier1UpdatedAtUptimeMs,
        shizukuCapturedAtUptimeMs = shizukuSnap?.capturedAtUptimeMs ?: 0L,
        shizukuTopTaskIsVisible = shizukuSnap?.isTopTaskVisible ?: false,
        pendingLaunch = fgState.pendingLaunch,
        nowUptimeMs = nowUptimeMs,
        tier1IsConfirmedHomeWithoutPackage = fgState.isConfirmedHomeWithoutPackage,
        tier1TrackedWebApkWindowPresent = tier1TrackedWebApkWindowPresent,
        shizukuTopTaskIsWebApkHost = (shizukuSnap?.topTaskIsWebApkHost == true) ||
            shizukuWebApkHostFallback,
        tier1TrackedHostedWindowPresent = tier1TrackedHostedWindowPresent,
        shizukuTopTaskIsHostedStub = shizukuSnap?.topTaskIsHostedStub
            ?: shizukuHostedStubFallback,
        shizukuTopTaskIsExplicitHostOwn = shizukuSnap?.topTaskIsExplicitHostOwn
            ?: shizukuExplicitHostOwnFallback,
        tier1UnresolvedWebApkWindowActive = tier1UnresolvedWebApkWindowActive,
    )
}

internal fun resolveLiveExternalForegroundApp(
    currentForegroundApp: AppProfileKey?,
    shizukuTopTaskApp: AppProfileKey?,
    mruExternalForegroundApp: AppProfileKey?,
    ownPackageName: String,
    knownNonAppPackages: Set<String>,
    tier1UpdatedAtUptimeMs: Long = 0L,
    shizukuCapturedAtUptimeMs: Long = 0L,
    shizukuTopTaskIsVisible: Boolean = true,
    pendingLaunch: PendingLaunchState? = null,
    nowUptimeMs: Long = 0L,
    pendingLaunchTtlMs: Long = ForegroundResolutionCoordinator.DEFAULT_PENDING_LAUNCH_TTL_MS,
    tier1IsConfirmedHomeWithoutPackage: Boolean = false,
    tier1TrackedWebApkWindowPresent: Boolean = false,
    shizukuTopTaskIsWebApkHost: Boolean = false,
    tier1TrackedHostedWindowPresent: Boolean = false,
    shizukuTopTaskIsHostedStub: Boolean = false,
    shizukuTopTaskIsExplicitHostOwn: Boolean = false,
    tier1UnresolvedWebApkWindowActive: Boolean = false,
): AppProfileKey? {
    val tier1 = normalizeTier1ExternalForegroundApp(
        currentForegroundApp = currentForegroundApp,
        knownNonAppPackages = knownNonAppPackages,
    )
    val tier2 = if (shizukuTopTaskIsVisible) {
        normalizeTier2ShizukuForegroundApp(
            shizukuTopTaskApp = shizukuTopTaskApp,
            ownPackageName = ownPackageName,
            knownNonAppPackages = knownNonAppPackages,
        )
    } else {
        null
    }

    if (pendingLaunch != null && pendingLaunch.isActiveAt(nowUptimeMs, pendingLaunchTtlMs)) {
        val pendingApp = normalizeTier1ExternalForegroundApp(
            currentForegroundApp = safeProfileKeyOrNull(
                pendingLaunch.targetPackage,
                pendingLaunch.targetUserId,
            ),
            knownNonAppPackages = knownNonAppPackages,
        )
        val originApp = safeProfileKeyOrNull(
            pendingLaunch.originPackage,
            pendingLaunch.originUserId,
        )
        if (pendingApp != null) {
            if (tier1 != null &&
                tier1 != pendingApp &&
                tier1 != originApp &&
                tier1UpdatedAtUptimeMs > pendingLaunch.launchedAtUptimeMs
            ) {
                return tier1
            }
            val blockChromeMaskingPendingWebApk =
                WebApkIdentityResolver.isWebApkPackage(pendingApp.packageName) &&
                    tier2?.packageName == WebApkIdentityResolver.CHROME_PACKAGE &&
                    (tier1TrackedWebApkWindowPresent || shizukuTopTaskIsWebApkHost)
            val blockHostMaskingPendingStub =
                HostedAppIdentityResolver.isStubHostedBy(pendingApp.packageName, tier2?.packageName) &&
                    tier2?.userId == pendingApp.userId
            if (!blockChromeMaskingPendingWebApk &&
                !blockHostMaskingPendingStub &&
                tier2 != null &&
                tier2 != pendingApp &&
                tier2 != originApp &&
                shizukuCapturedAtUptimeMs > pendingLaunch.launchedAtUptimeMs
            ) {
                return tier2
            }
            return pendingApp
        }
    }

    if (tier1 == null && tier1IsConfirmedHomeWithoutPackage) {
        if (tier2 != null && shizukuCapturedAtUptimeMs > tier1UpdatedAtUptimeMs) {
            return tier2
        }
        return null
    }

    if (tier1 == null && tier1UnresolvedWebApkWindowActive) {
        if (tier2 != null &&
            tier2.packageName != WebApkIdentityResolver.CHROME_PACKAGE &&
            shizukuCapturedAtUptimeMs >= tier1UpdatedAtUptimeMs
        ) {
            return tier2
        }
        val normalizedOwn = ownPackageName.trim()
        return mruExternalForegroundApp?.takeIf { app ->
            WebApkIdentityResolver.isWebApkPackage(app.packageName) &&
                app.packageName != normalizedOwn &&
                app.packageName != WindowSnapshotAnalyzer.SYSTEM_UI_PACKAGE &&
                app.packageName !in knownNonAppPackages
        }
    }

    if (tier1 != null && tier2 != null) {
        val blockChromeMaskingWebApk =
            WebApkIdentityResolver.isWebApkPackage(tier1.packageName) &&
                tier2.packageName == WebApkIdentityResolver.CHROME_PACKAGE &&
                (tier1TrackedWebApkWindowPresent || shizukuTopTaskIsWebApkHost)
        val blockHostMaskingStub =
            HostedAppIdentityResolver.isStubHostedBy(tier1.packageName, tier2.packageName) &&
                tier1.userId == tier2.userId &&
                !shizukuTopTaskIsExplicitHostOwn &&
                (tier1TrackedHostedWindowPresent || shizukuTopTaskIsHostedStub)
        if (blockChromeMaskingWebApk || blockHostMaskingStub) {
            return tier1
        }
        return if (shizukuCapturedAtUptimeMs > tier1UpdatedAtUptimeMs) {
            tier2
        } else {
            tier1
        }
    }
    if (tier1 != null) {
        return tier1
    }
    if (tier2 != null) {
        return tier2
    }
    val normalizedOwn = ownPackageName.trim()
    return mruExternalForegroundApp?.takeIf { app ->
        app.packageName != normalizedOwn &&
            app.packageName != WindowSnapshotAnalyzer.SYSTEM_UI_PACKAGE &&
            app.packageName !in knownNonAppPackages
    }
}

internal fun resolveServiceVisibleSplitApps(
    tracker: SplitScreenVisibleAppsTracker,
    foregroundCoordinator: ForegroundResolutionCoordinator,
    screenBounds: ScreenRect,
    windows: List<ObservedWindow>,
    effectiveForegroundApp: AppProfileKey?,
    shizukuVisibleApps: Set<AppProfileKey>,
    ownPackageName: String,
    homePackages: Set<String>,
    knownNonAppPackages: Set<String>,
    knownValidForegroundPackages: Set<String>?,
    nowUptimeMs: Long,
): Set<AppProfileKey> = tracker.resolveVisibleSplitApps(
    screenBounds = screenBounds,
    windows = windows,
    effectiveForegroundApp = effectiveForegroundApp,
    windowAppLookup = { winId -> foregroundCoordinator.peekTrackedWindowApp(winId) },
    shizukuVisibleApps = shizukuVisibleApps,
    ownPackageName = ownPackageName,
    homePackages = homePackages,
    knownNonAppPackages = knownNonAppPackages,
    knownValidForegroundPackages = knownValidForegroundPackages,
    nowUptimeMs = nowUptimeMs,
)

internal fun shouldIgnoreAccessibilityEventDuringQuickSearch(
    isQuickSearchOpen: Boolean,
    eventType: Int,
    eventPackageName: String?,
    ownPackageName: String,
    knownImePackages: Set<String>,
): Boolean {
    if (!isQuickSearchOpen) return false
    if (eventType != WindowSnapshotAnalyzer.TYPE_WINDOW_STATE_CHANGED_EVENT) return false
    val pkg = eventPackageName?.trim().orEmpty()
    if (pkg.isEmpty()) return false
    return pkg == ownPackageName.trim() ||
        pkg == WindowSnapshotAnalyzer.SYSTEM_UI_PACKAGE ||
        pkg in knownImePackages
}

internal fun shouldInvalidateMultiProfile4bCache(
    outcome: ForegroundWinEventOutcome,
    multiProfilePackages: Set<String>,
): Boolean {
    if (outcome.requiresAsyncWebApkRefresh || outcome.requiresDualProfileDisambiguation) {
        return false
    }
    val pkg = outcome.packageName ?: return false
    return pkg in multiProfilePackages &&
        (pkg != outcome.prevForeground || outcome.userId != outcome.prevUserId)
}

internal fun dispatchNonDeferred4bRefresh(
    outcome: ForegroundWinEventOutcome,
    multiProfilePackages: Set<String>,
    isShizukuReady: Boolean,
    isCacheExpired: () -> Boolean,
    invalidateCache: () -> Unit,
    emitRefresh: () -> Unit,
): Boolean {
    if (shouldInvalidateMultiProfile4bCache(outcome, multiProfilePackages)) {
        invalidateCache()
        if (isShizukuReady) {
            emitRefresh()
            return true
        }
        return false
    }
    if (isShizukuReady && isCacheExpired()) {
        emitRefresh()
        return true
    }
    return false
}

internal val DUAL_PROFILE_REAL_ACTIVITY_SETTLE_DELAYS_MS: LongArray = longArrayOf(150L)
internal val DUAL_PROFILE_STARTING_WINDOW_SETTLE_DELAYS_MS: LongArray = longArrayOf(180L, 320L, 500L)

internal suspend fun runDualProfileUsageStatsDisambiguation(
    foregroundCoordinator: ForegroundResolutionCoordinator,
    mruEngine: MruEngine,
    packageName: String,
    secondaryUserId: Int,
    expectedWindowId: Int,
    expectedEpoch: Long,
    isStartingWindow: Boolean,
    transitionStartedEpochMs: Long,
    prevForegroundApp: AppProfileKey?,
    isSessionValid: () -> Boolean,
    windowsProvider: () -> List<ObservedWindow>,
    screenBoundsProvider: () -> ScreenRect,
    uptimeMsProvider: () -> Long,
    onResolvedUiRefresh: () -> Unit = {},
    delayFn: suspend (Long) -> Unit = { ms -> kotlinx.coroutines.delay(ms) },
) {
    val delays = if (isStartingWindow) {
        DUAL_PROFILE_STARTING_WINDOW_SETTLE_DELAYS_MS
    } else {
        DUAL_PROFILE_REAL_ACTIVITY_SETTLE_DELAYS_MS
    }
    for (i in delays.indices) {
        if (!isSessionValid() || !foregroundCoordinator.isDualProfileEpochActive(expectedEpoch)) {
            return
        }
        delayFn(delays[i])
        if (!isSessionValid() || !foregroundCoordinator.isDualProfileEpochActive(expectedEpoch)) {
            return
        }
        val windows = windowsProvider()
        val bounds = screenBoundsProvider()
        val splitActive = WindowSnapshotAnalyzer.isSplitScreenMultiWindowActive(bounds, windows)
        val otherPersonalWin = foregroundCoordinator.hasOtherWindowMappedToApp(
            excludeWindowId = expectedWindowId,
            packageName = packageName,
            userId = AppProfileKey.PERSONAL_USER_ID,
            windows = windows,
        )
        val candidateUid = mruEngine.resolveDualProfileUserIdFromUsageStats(
            packageName = packageName,
            secondaryUserId = secondaryUserId,
            transitionStartedEpochMs = transitionStartedEpochMs,
            isSplitScreenActive = splitActive,
            personalAlreadyMappedOnOtherWindow = otherPersonalWin,
            prevForegroundApp = prevForegroundApp,
        )
        if (!isSessionValid() || !foregroundCoordinator.isDualProfileEpochActive(expectedEpoch)) {
            return
        }
        when {
            candidateUid == null -> {
                val res = foregroundCoordinator.onExternalDualProfileResolved(
                    packageName = packageName,
                    resolvedUserId = AppProfileKey.PERSONAL_USER_ID,
                    nowUptimeMs = uptimeMsProvider(),
                    expectedWindowId = expectedWindowId,
                    expectedEpoch = expectedEpoch,
                    windows = windows,
                )
                if (res?.correctedApp != null) {
                    mruEngine.enqueueProfileAttributionCorrection(
                        packageName = res.correctedApp.packageName,
                        fromUserId = res.previousUserId,
                        toUserId = res.correctedApp.userId,
                        chainId = res.chainId,
                        updateCurrentForeground = res.targetWindowIsActive,
                    )
                    onResolvedUiRefresh()
                } else if (res != null && res.confirmedChainId > 0L) {
                    mruEngine.enqueueConfirmProvisionalProfile(
                        chainId = res.confirmedChainId,
                        resolvedUserId = res.resolvedUserId,
                    )
                }
                return
            }
            candidateUid == AppProfileKey.PERSONAL_USER_ID -> {
                val res = foregroundCoordinator.onExternalDualProfileResolved(
                    packageName = packageName,
                    resolvedUserId = AppProfileKey.PERSONAL_USER_ID,
                    nowUptimeMs = uptimeMsProvider(),
                    expectedWindowId = expectedWindowId,
                    expectedEpoch = expectedEpoch,
                    windows = windows,
                )
                if (res?.correctedApp != null) {
                    mruEngine.enqueueProfileAttributionCorrection(
                        packageName = res.correctedApp.packageName,
                        fromUserId = res.previousUserId,
                        toUserId = res.correctedApp.userId,
                        chainId = res.chainId,
                        updateCurrentForeground = res.targetWindowIsActive,
                    )
                    onResolvedUiRefresh()
                } else if (res != null && res.confirmedChainId > 0L) {
                    mruEngine.enqueueConfirmProvisionalProfile(
                        chainId = res.confirmedChainId,
                        resolvedUserId = res.resolvedUserId,
                    )
                }
                return
            }
            candidateUid == secondaryUserId -> {
                if (!isStartingWindow && i == delays.lastIndex) {
                    val res = foregroundCoordinator.onExternalDualProfileResolved(
                        packageName = packageName,
                        resolvedUserId = secondaryUserId,
                        nowUptimeMs = uptimeMsProvider(),
                        expectedWindowId = expectedWindowId,
                        expectedEpoch = expectedEpoch,
                        windows = windows,
                    )
                    if (res?.correctedApp != null) {
                        mruEngine.enqueueProfileAttributionCorrection(
                            packageName = res.correctedApp.packageName,
                            fromUserId = res.previousUserId,
                            toUserId = res.correctedApp.userId,
                            chainId = res.chainId,
                            updateCurrentForeground = res.targetWindowIsActive,
                        )
                        onResolvedUiRefresh()
                    } else if (res != null && res.confirmedChainId > 0L) {
                        mruEngine.enqueueConfirmProvisionalProfile(
                            chainId = res.confirmedChainId,
                            resolvedUserId = res.resolvedUserId,
                        )
                    }
                }
            }
        }
    }
}
