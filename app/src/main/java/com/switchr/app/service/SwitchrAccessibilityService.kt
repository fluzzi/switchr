package com.switchr.app.service

import android.accessibilityservice.AccessibilityService
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Rect
import android.os.Build
import android.util.Log
import android.view.WindowInsets
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityWindowInfo
import android.view.inputmethod.InputMethodManager
import com.switchr.app.render.NoOpSwitcherRenderer
import com.switchr.app.render.SwitcherRenderer
import com.switchr.app.trigger.EdgeTriggerConfig
import com.switchr.app.trigger.EdgeTriggerDiagnosticsState
import com.switchr.app.trigger.EdgeTriggerOverlayCoordinator
import com.switchr.app.trigger.EdgeTriggerRuntimeHub
import com.switchr.app.trigger.ObservedWindow
import com.switchr.app.trigger.ScreenRect
import com.switchr.app.trigger.WindowKind
import com.switchr.app.trigger.WindowManagerEdgeTriggerController
import com.switchr.app.trigger.WindowSnapshotAnalyzer
import java.util.Collections
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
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

    private val renderer: SwitcherRenderer = NoOpSwitcherRenderer()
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
    private val tempBoundsRect = Rect()
    private val sessionObservedImePackages: MutableSet<String> = Collections.synchronizedSet(mutableSetOf())

    @Volatile
    private var knownNonAppPackages: Set<String> = WindowSnapshotAnalyzer.DEFAULT_NON_APP_PACKAGES

    @Volatile
    private var currentForegroundPackage: String? = null

    override fun onServiceConnected() {
        super.onServiceConnected()
        teardownTriggerSession()

        val sessionId = coordinator.onConnected()
        instanceSessionId = sessionId
        currentForegroundPackage = null
        sessionObservedImePackages.clear()
        refreshKnownNonAppPackages()

        val passthroughSupported = Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU
        runtimeHub.onSessionConnected(
            sessionId = sessionId,
            passthroughApiSupported = passthroughSupported,
        )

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
            ),
            onErrorLogger = { message, error -> Log.e(TAG, message, error) },
        )
        overlayCoordinator = localCoordinator

        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        serviceScope = scope
        scope.launch {
            runtimeHub.configFlow.collect {
                if (instanceSessionId == sessionId) {
                    refreshOverlayEnvironment()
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
            currentForegroundPackage = WindowSnapshotAnalyzer.resolveForegroundAppPackage(
                currentForegroundPackage = currentForegroundPackage,
                eventType = eventType,
                eventWindowId = windowId,
                eventPackageName = eventPackageName,
                windows = observedWindows,
                knownNonAppPackages = knownNonAppPackages,
            )
        }

        refreshOverlayEnvironment(preloadedWindows = observedWindows)
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        refreshKnownNonAppPackages()
        refreshOverlayEnvironment()
    }

    override fun onInterrupt() {
        // Intentional no-op: interruption affects feedback only, not session lifecycle.
    }

    override fun onUnbind(intent: Intent?): Boolean {
        teardownTriggerSession()
        coordinator.onDisconnected()
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        teardownTriggerSession()
        coordinator.onDisconnected()
        super.onDestroy()
    }

    private fun refreshKnownNonAppPackages() {
        val imePackages = runCatching {
            val imm = getSystemService(InputMethodManager::class.java)
            imm?.enabledInputMethodList
                ?.mapNotNull { info ->
                    info.packageName?.trim()?.takeIf { it.isNotEmpty() && it != resolvedOwnPackage }
                }
                .orEmpty()
        }.getOrDefault(emptyList())

        val combined = LinkedHashSet<String>(
            WindowSnapshotAnalyzer.DEFAULT_NON_APP_PACKAGES.size +
                imePackages.size +
                sessionObservedImePackages.size,
        )
        combined.addAll(WindowSnapshotAnalyzer.DEFAULT_NON_APP_PACKAGES)
        combined.addAll(imePackages)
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
        activeCoordinator.evaluateAndApply(
            env = env,
            config = runtimeHub.configFlow.value,
        )
    }

    private fun teardownTriggerSession() {
        val closingId = instanceSessionId
        instanceSessionId = 0L
        currentForegroundPackage = null
        val scopeToCancel = serviceScope
        serviceScope = null
        val coordinatorToTeardown = overlayCoordinator
        overlayCoordinator = null

        try {
            scopeToCancel?.cancel()
            if (coordinatorToTeardown != null) {
                val shouldClearPassthrough = runtimeHub.isCurrentActiveSession(closingId)
                coordinatorToTeardown.teardown(clearPassthrough = shouldClearPassthrough)
            }
        } finally {
            runtimeHub.onSessionDisconnected(closingId)
        }
    }

    companion object {
        private const val TAG = "SwitchrA11yService"
        private const val DEFAULT_PACKAGE_NAME = "com.switchr.app"

        private val sessionCounter = AtomicLong(0L)
        private val mutableConnectionState = MutableStateFlow(ServiceConnectionState())
        val connectionState: StateFlow<ServiceConnectionState> = mutableConnectionState.asStateFlow()

        internal val runtimeHub = EdgeTriggerRuntimeHub(ownPackageName = DEFAULT_PACKAGE_NAME)
        val triggerConfig: StateFlow<EdgeTriggerConfig> = runtimeHub.configFlow.asStateFlow()
        val triggerDiagnostics: StateFlow<EdgeTriggerDiagnosticsState> = runtimeHub.diagnosticsFlow.asStateFlow()

        fun updateTriggerConfig(transform: (EdgeTriggerConfig) -> EdgeTriggerConfig) {
            runtimeHub.updateConfig(transform)
        }

        fun resetTriggerConfig() {
            runtimeHub.resetConfig()
        }

        fun resetSwipeTelemetry() {
            runtimeHub.resetSwipeTelemetry()
        }
    }
}
