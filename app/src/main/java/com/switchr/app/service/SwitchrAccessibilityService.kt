package com.switchr.app.service

import android.accessibilityservice.AccessibilityService
import android.content.Intent
import android.content.pm.LauncherApps
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Rect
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
import com.switchr.app.model.EdgeSide
import com.switchr.app.model.SwitcherItemModel
import com.switchr.app.model.SwitcherRenderState
import com.switchr.app.mru.AndroidGlobalActionPerformer
import com.switchr.app.mru.AndroidHomePackageResolver
import com.switchr.app.mru.AppSwitcherActionCoordinator
import com.switchr.app.mru.GlobalActionPerformer
import com.switchr.app.mru.ImePackageExtractor
import com.switchr.app.mru.MruEngine
import com.switchr.app.mru.MruRuntimeCommand
import com.switchr.app.mru.MruRuntimeHub
import com.switchr.app.mru.MruRuntimeSnapshot
import com.switchr.app.mru.PrivilegedMruSyncCoordinator
import com.switchr.app.mru.SwitchrMruStoreProvider
import com.switchr.app.mru.SystemGlobalAction
import com.switchr.app.mru.TriggerMruSyncCoordinator
import com.switchr.app.privileged.PrivilegedCapabilityState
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
import com.switchr.app.trigger.ObservedWindow
import com.switchr.app.trigger.ScreenRect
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
    private var currentForegroundPackage: String? = null

    override fun onServiceConnected() {
        super.onServiceConnected()
        teardownTriggerSession(restoreSystemBackOnDisconnect = false)

        val sessionId = coordinator.onConnected()
        instanceSessionId = sessionId
        currentForegroundPackage = null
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
            onPackageNotFound = { missingPkg ->
                scope.launch {
                    engine.onPackageRemoved(missingPkg)
                    iconRepo.onPackageRemoved(missingPkg)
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
            liveForegroundPackageProvider = {
                resolveLiveExternalForegroundPackage(
                    currentForegroundPackage = currentForegroundPackage,
                    shizukuTopTaskPackage = shizukuController?.peekCachedRunningTasksSnapshot()?.topTaskPackage,
                    mruExternalForegroundPackage = engine.state.value.currentExternalForegroundPackage,
                    ownPackageName = resolvedOwnPackage,
                    knownNonAppPackages = knownNonAppPackages,
                )
            },
            onGestureStarted = {
                val ctrl = shizukuController
                if (ctrl != null &&
                    ctrl.capabilityState is PrivilegedCapabilityState.ShizukuReady &&
                    ctrl.isRunningTasksCacheExpired()
                ) {
                    localRefreshFlow.tryEmit(Unit)
                }
            },
            onItemClosed = { closedItem ->
                val activeFg = currentForegroundPackage
                if (activeFg != null &&
                    (activeFg == closedItem.packageName || activeFg == closedItem.secondaryPackageName)
                ) {
                    currentForegroundPackage = null
                }
                scope.launch(Dispatchers.IO) {
                    if (instanceSessionId == sessionId) {
                        engine.onAppForceClosed(closedItem.packageName)
                        if (closedItem.secondaryPackageName != null) {
                            engine.onAppForceClosed(closedItem.secondaryPackageName)
                        }
                        localRefreshFlow.tryEmit(Unit)
                    }
                }
            },
            debugTier1Provider = {
                normalizeTier1ExternalForeground(
                    currentForegroundPackage = currentForegroundPackage,
                    knownNonAppPackages = knownNonAppPackages,
                )
            },
            debugTier2Provider = {
                normalizeTier2ShizukuForeground(
                    shizukuTopTaskPackage = shizukuController?.peekCachedRunningTasksSnapshot()?.topTaskPackage,
                    ownPackageName = resolvedOwnPackage,
                    knownNonAppPackages = knownNonAppPackages,
                )
            },
            gestureTraceSink = localDebugTracer,
        )
        switcherCoordinator = localSwitcherCoordinator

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
            mruRuntimeHub.commandsFlow.collect { command ->
                if (instanceSessionId != sessionId) return@collect
                val activeActions = actionCoordinator ?: return@collect
                when (command) {
                    is MruRuntimeCommand.PerformGlobalAction -> {
                        localActionChannel.trySend {
                            if (instanceSessionId == sessionId) {
                                val result = activeActions.performSystemAction(command.action)
                                Log.i(MRU_TAG, "globalAction=${command.action} result=$result")
                            }
                        }
                    }

                    is MruRuntimeCommand.QuickSwitchPrevious -> {
                        val transitionMode = switcherRuntimeHub.configFlow.value.appLaunchTransitionMode
                        localActionChannel.trySend {
                            if (instanceSessionId == sessionId) {
                                val result = activeActions.quickSwitchToPrevious(
                                    engine.state.value,
                                    transitionMode = transitionMode,
                                )
                                Log.i(MRU_TAG, "quickSwitch result=$result")
                            }
                        }
                    }

                    is MruRuntimeCommand.SwitchToPackage -> {
                        val transitionMode = switcherRuntimeHub.configFlow.value.appLaunchTransitionMode
                        localActionChannel.trySend {
                            if (instanceSessionId == sessionId) {
                                val result = activeActions.switchToApp(
                                    command.packageName,
                                    transitionMode = transitionMode,
                                )
                                Log.i(MRU_TAG, "switchTo pkg=${command.packageName} result=$result")
                            }
                        }
                    }

                    is MruRuntimeCommand.LaunchAdjacentPackage -> {
                        val transitionMode = switcherRuntimeHub.configFlow.value.appLaunchTransitionMode
                        localActionChannel.trySend {
                            if (instanceSessionId == sessionId) {
                                val result = activeActions.launchAdjacent(
                                    packageName = command.packageName,
                                    requestSplitScreenFirst = command.requestSplitScreenFirst,
                                    transitionMode = transitionMode,
                                )
                                Log.i(
                                    MRU_TAG,
                                    "launchAdjacent pkg=${command.packageName} splitFirst=${command.requestSplitScreenFirst} result=$result",
                                )
                            }
                        }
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

        val observedWindows = snapshotWindows()
        if (eventType == WindowSnapshotAnalyzer.TYPE_WINDOW_STATE_CHANGED_EVENT) {
            val pkg = eventPackageName?.trim().orEmpty()
            val windowId = event.windowId
            if (windowId >= 0 && pkg.isNotEmpty() && pkg != resolvedOwnPackage) {
                val matchKind = observedWindows.firstOrNull { it.id == windowId }?.kind
                if (matchKind == WindowKind.INPUT_METHOD && sessionObservedImePackages.add(pkg)) {
                    refreshKnownNonAppPackages()
                }
            }
            val prevFg = currentForegroundPackage
            val resolution = WindowSnapshotAnalyzer.resolveForegroundAppPackageDetailed(
                currentForegroundPackage = prevFg,
                eventType = eventType,
                eventWindowId = windowId,
                eventPackageName = eventPackageName,
                windows = observedWindows,
                knownNonAppPackages = knownNonAppPackages,
                ownPackageName = resolvedOwnPackage,
                knownValidForegroundPackages = cachedValidForegroundPackages,
                homePackages = cachedHomePackages,
            )
            currentForegroundPackage = resolution.packageName
            val activeTracer = sessionDebugTracer
            if (activeTracer != null && activeTracer.isEnabled) {
                activeTracer.recordWinEvent(
                    eventPackageName = eventPackageName,
                    eventWindowId = windowId,
                    matchedWindowKind = resolution.matchedWindowKind,
                    prevForeground = prevFg,
                    nextForeground = resolution.packageName,
                    reason = resolution.reason,
                )
            }
            val fgPkg = currentForegroundPackage
            shizukuController?.notifyForegroundIsHome(
                isHome = fgPkg != null && fgPkg in cachedHomePackages,
                uptimeMs = SystemClock.uptimeMillis(),
            )
            mruEngine?.enqueueWindowStateChanged(
                eventType = eventType,
                eventWindowId = windowId,
                eventPackageName = eventPackageName,
                eventClassName = event.className?.toString(),
                observedWindows = observedWindows,
                dynamicImePackages = knownNonAppPackages,
            )
            val ctrl = shizukuController
            if (ctrl != null &&
                ctrl.capabilityState is PrivilegedCapabilityState.ShizukuReady &&
                ctrl.isRunningTasksCacheExpired()
            ) {
                privilegedRefreshFlow?.tryEmit(Unit)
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
                    refreshHomePackagesCache()
                    scope.launch {
                        engine.onPackageRemoved(packageName)
                        iconRepo.onPackageRemoved(packageName)
                    }
                }
            }

            override fun onPackageAdded(packageName: String, user: UserHandle) {
                if (instanceSessionId == sessionId) {
                    refreshHomePackagesCache()
                    scope.launch {
                        engine.onPackageAdded(packageName)
                        iconRepo.onPackageAdded(packageName)
                    }
                }
            }

            override fun onPackageChanged(packageName: String, user: UserHandle) {
                if (instanceSessionId == sessionId) {
                    refreshHomePackagesCache()
                    scope.launch {
                        engine.onPackageChanged(packageName)
                        iconRepo.onPackageChanged(packageName)
                    }
                }
            }

            override fun onPackagesAvailable(
                packageNames: Array<out String>,
                user: UserHandle,
                replacing: Boolean,
            ) {
                if (instanceSessionId == sessionId) {
                    refreshHomePackagesCache()
                    val list = packageNames.toList()
                    scope.launch {
                        engine.onPackagesAvailable(list, replacing)
                        iconRepo.onPackagesAvailable(list, replacing)
                    }
                }
            }

            override fun onPackagesUnavailable(
                packageNames: Array<out String>,
                user: UserHandle,
                replacing: Boolean,
            ) {
                if (instanceSessionId == sessionId) {
                    refreshHomePackagesCache()
                    val list = packageNames.toList()
                    scope.launch {
                        engine.onPackagesUnavailable(list, replacing)
                        iconRepo.onPackagesUnavailable(list, replacing)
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
            return
        }
        val combined = LinkedHashSet<String>(snapshot.launchableApps.size + cachedHomePackages.size)
        for (app in snapshot.launchableApps) {
            val pkg = app.packageName.trim()
            if (pkg.isNotEmpty() && pkg != resolvedOwnPackage) {
                combined.add(pkg)
            }
        }
        for (home in cachedHomePackages) {
            val pkg = home.trim()
            if (pkg.isNotEmpty() && pkg != resolvedOwnPackage) {
                combined.add(pkg)
            }
        }
        cachedValidForegroundPackages = if (combined.isEmpty()) {
            null
        } else {
            java.util.Set.copyOf(combined)
        }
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

    private fun snapshotWindows(): List<ObservedWindow> {
        val rawWindows = runCatching { windows }.getOrNull() ?: return emptyList()
        if (rawWindows.isEmpty()) return emptyList()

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
            )
        }
        return result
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

    private fun refreshOverlayEnvironment(preloadedWindows: List<ObservedWindow>? = null) {
        val activeCoordinator = overlayCoordinator ?: return
        val (screenBounds, statusBarInsetVisible) = readScreenBoundsAndStatusBarInset()
        val density = resources.displayMetrics.density
        val windowsList = preloadedWindows ?: snapshotWindows()
        val env = WindowSnapshotAnalyzer.analyze(
            screenBounds = screenBounds,
            density = density,
            foregroundAppPackage = currentForegroundPackage,
            windows = windowsList,
            statusBarInsetVisible = statusBarInsetVisible,
        )
        val config = runtimeHub.configFlow.value
        switcherCoordinator?.onEnvironmentChanged(
            screenBounds = env.screenBounds,
            suppressedByFullscreen = config.autoHideInFullscreen && env.isFullscreen,
        )
        activeCoordinator.evaluateAndApply(
            env = env,
            config = config,
        )
    }

    private fun teardownTriggerSession(restoreSystemBackOnDisconnect: Boolean = false) {
        val closingId = instanceSessionId
        instanceSessionId = 0L
        currentForegroundPackage = null
        cachedValidForegroundPackages = null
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

internal fun resolveLiveExternalForegroundPackage(
    currentForegroundPackage: String?,
    shizukuTopTaskPackage: String?,
    mruExternalForegroundPackage: String?,
    ownPackageName: String,
    knownNonAppPackages: Set<String>,
): String? {
    val tier1 = normalizeTier1ExternalForeground(
        currentForegroundPackage = currentForegroundPackage,
        knownNonAppPackages = knownNonAppPackages,
    )
    if (tier1 != null) {
        return tier1
    }
    val tier2 = normalizeTier2ShizukuForeground(
        shizukuTopTaskPackage = shizukuTopTaskPackage,
        ownPackageName = ownPackageName,
        knownNonAppPackages = knownNonAppPackages,
    )
    if (tier2 != null) {
        return tier2
    }
    val normalizedOwn = ownPackageName.trim()
    return mruExternalForegroundPackage?.trim()?.takeIf { pkg ->
        pkg.isNotEmpty() &&
            pkg != normalizedOwn &&
            pkg != WindowSnapshotAnalyzer.SYSTEM_UI_PACKAGE &&
            pkg !in knownNonAppPackages
    }
}
