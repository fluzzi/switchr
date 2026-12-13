package com.switchr.app.service

import android.accessibilityservice.AccessibilityService
import android.content.Intent
import android.util.Log
import android.view.accessibility.AccessibilityEvent
import com.switchr.app.render.NoOpSwitcherRenderer
import com.switchr.app.render.SwitcherRenderer
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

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

    fun onConnected() {
        val id = nextSessionId()
        boundSessionId = id
        stateFlow.update {
            ServiceConnectionState(
                isConnected = true,
                lastForegroundPackage = null,
                sessionId = id,
            )
        }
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
 * Base AccessibilityService for Switchr. Observes window transition metadata strictly without inspecting node trees.
 */
class SwitchrAccessibilityService : AccessibilityService() {

    private val renderer: SwitcherRenderer = NoOpSwitcherRenderer()

    private val coordinator: AccessibilitySessionCoordinator by lazy {
        val resolvedOwnPackage = runCatching { packageName }.getOrDefault(DEFAULT_PACKAGE_NAME)
        AccessibilitySessionCoordinator(
            ownPackageName = resolvedOwnPackage,
            renderer = renderer,
            stateFlow = mutableConnectionState,
            nextSessionId = { sessionCounter.incrementAndGet() },
            onErrorLogger = { message, error -> Log.e(TAG, message, error) },
        )
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        coordinator.onConnected()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null) return
        coordinator.onEvent(
            eventType = event.eventType,
            eventPackageName = event.packageName?.toString(),
        )
    }

    override fun onInterrupt() {
        // Intentional no-op: interruption affects feedback only, not session lifecycle.
    }

    override fun onUnbind(intent: Intent?): Boolean {
        coordinator.onDisconnected()
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        coordinator.onDisconnected()
        super.onDestroy()
    }

    companion object {
        private const val TAG = "SwitchrA11yService"
        private const val DEFAULT_PACKAGE_NAME = "com.switchr.app"

        private val sessionCounter = AtomicLong(0L)
        private val mutableConnectionState = MutableStateFlow(ServiceConnectionState())
        val connectionState: StateFlow<ServiceConnectionState> = mutableConnectionState.asStateFlow()
    }
}
