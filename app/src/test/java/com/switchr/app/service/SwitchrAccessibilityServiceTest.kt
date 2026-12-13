package com.switchr.app.service

import android.content.Context
import android.view.View
import com.switchr.app.model.EdgeSide
import com.switchr.app.model.SwitcherItemModel
import com.switchr.app.model.SwitcherRenderState
import com.switchr.app.render.SwitcherRenderer
import java.lang.reflect.Modifier
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SwitchrAccessibilityServiceTest {

    private class RecordingRenderer(
        private val throwOnDismiss: Boolean = false,
    ) : SwitcherRenderer {
        override var currentState: SwitcherRenderState = SwitcherRenderState()
            private set

        var dismissCallCount: Int = 0
            private set

        override fun render(state: SwitcherRenderState) {
            currentState = state
        }

        override fun triggerQuickFlipFeedback(edge: EdgeSide, targetItem: SwitcherItemModel) = Unit

        override fun dismiss() {
            dismissCallCount++
            if (throwOnDismiss) {
                throw IllegalStateException("WindowManager detached during dismiss")
            }
            currentState = SwitcherRenderState()
        }
    }

    private fun createCoordinator(
        stateFlow: MutableStateFlow<ServiceConnectionState> = MutableStateFlow(ServiceConnectionState()),
        sessionCounter: AtomicLong = AtomicLong(0L),
        renderer: RecordingRenderer = RecordingRenderer(),
        errors: MutableList<Pair<String, Exception>> = mutableListOf(),
    ): AccessibilitySessionCoordinator = AccessibilitySessionCoordinator(
        ownPackageName = "com.switchr.app",
        renderer = renderer,
        stateFlow = stateFlow,
        nextSessionId = { sessionCounter.incrementAndGet() },
        onErrorLogger = { msg, ex -> errors += msg to ex },
    )

    @Test
    fun happyPathUpdatesForegroundPackageOnlyAfterConnect() {
        val stateFlow = MutableStateFlow(ServiceConnectionState())
        val coordinator = createCoordinator(stateFlow = stateFlow)

        assertFalse(stateFlow.value.isConnected)
        assertEquals(0L, stateFlow.value.sessionId)

        // Pre-connect event must be ignored
        coordinator.onEvent(
            AccessibilitySessionCoordinator.WINDOW_STATE_CHANGED_EVENT_TYPE,
            "org.telegram.messenger",
        )
        assertNull(stateFlow.value.lastForegroundPackage)
        assertFalse(stateFlow.value.isConnected)

        coordinator.onConnected()
        assertTrue(stateFlow.value.isConnected)
        assertEquals(1L, stateFlow.value.sessionId)

        coordinator.onEvent(
            AccessibilitySessionCoordinator.WINDOW_STATE_CHANGED_EVENT_TYPE,
            "org.telegram.messenger",
        )
        assertEquals("org.telegram.messenger", stateFlow.value.lastForegroundPackage)
    }

    @Test
    fun eventAfterDisconnectIsIgnoredAndReconnectRestoresLiveness() {
        val stateFlow = MutableStateFlow(ServiceConnectionState())
        val coordinator = createCoordinator(stateFlow = stateFlow)

        coordinator.onConnected()
        assertTrue(stateFlow.value.isConnected)

        coordinator.onDisconnected()
        assertFalse(stateFlow.value.isConnected)
        assertNull(stateFlow.value.lastForegroundPackage)

        // Event after disconnect must be ignored
        coordinator.onEvent(
            AccessibilitySessionCoordinator.WINDOW_STATE_CHANGED_EVENT_TYPE,
            "org.signal.android",
        )
        assertFalse(stateFlow.value.isConnected)
        assertNull(stateFlow.value.lastForegroundPackage)

        // Reconnect restores liveness with higher sessionId
        coordinator.onConnected()
        assertTrue(stateFlow.value.isConnected)
        assertEquals(2L, stateFlow.value.sessionId)

        coordinator.onEvent(
            AccessibilitySessionCoordinator.WINDOW_STATE_CHANGED_EVENT_TYPE,
            "org.signal.android",
        )
        assertEquals("org.signal.android", stateFlow.value.lastForegroundPackage)
    }

    @Test
    fun doubleTeardownIsIdempotentAndRendererExceptionDoesNotPropagate() {
        val stateFlow = MutableStateFlow(ServiceConnectionState())
        val failingRenderer = RecordingRenderer(throwOnDismiss = true)
        val loggedErrors = mutableListOf<Pair<String, Exception>>()
        val coordinator = createCoordinator(
            stateFlow = stateFlow,
            renderer = failingRenderer,
            errors = loggedErrors,
        )

        coordinator.onConnected()
        assertTrue(stateFlow.value.isConnected)

        // First teardown (simulating onUnbind)
        coordinator.onDisconnected()
        assertFalse(stateFlow.value.isConnected)
        assertEquals(1, failingRenderer.dismissCallCount)
        assertEquals(1, loggedErrors.size)

        // Second teardown (simulating onDestroy)
        coordinator.onDisconnected()
        assertFalse(stateFlow.value.isConnected)
        assertEquals(2, failingRenderer.dismissCallCount)
        assertEquals(2, loggedErrors.size)
    }

    @Test
    fun overlappingInstanceTeardownDoesNotClobberNewSessionState() {
        val sharedState = MutableStateFlow(ServiceConnectionState())
        val sharedCounter = AtomicLong(0L)
        val renderer1 = RecordingRenderer()
        val renderer2 = RecordingRenderer()

        val coord1 = createCoordinator(
            stateFlow = sharedState,
            sessionCounter = sharedCounter,
            renderer = renderer1,
        )
        val coord2 = createCoordinator(
            stateFlow = sharedState,
            sessionCounter = sharedCounter,
            renderer = renderer2,
        )

        coord1.onConnected()
        assertEquals(1L, sharedState.value.sessionId)

        // OS starts new service instance before old one finishes onDestroy
        coord2.onConnected()
        assertEquals(2L, sharedState.value.sessionId)
        assertTrue(sharedState.value.isConnected)

        // Late teardown from old instance must dismiss renderer1 but preserve coord2's active session
        coord1.onDisconnected()
        assertEquals(1, renderer1.dismissCallCount)
        assertEquals(0, renderer2.dismissCallCount)
        assertTrue(sharedState.value.isConnected)
        assertEquals(2L, sharedState.value.sessionId)

        // Stale event sent to coord1 is ignored, while coord2 remains active
        coord1.onEvent(
            AccessibilitySessionCoordinator.WINDOW_STATE_CHANGED_EVENT_TYPE,
            "com.stale.app",
        )
        assertNull(sharedState.value.lastForegroundPackage)

        coord2.onEvent(
            AccessibilitySessionCoordinator.WINDOW_STATE_CHANGED_EVENT_TYPE,
            "com.android.chrome",
        )
        assertEquals("com.android.chrome", sharedState.value.lastForegroundPackage)

        // Teardown of active coord2 resets state cleanly
        coord2.onDisconnected()
        assertEquals(ServiceConnectionState(), sharedState.value)
    }

    @Test
    fun ignoresOwnPackageBlankNamesAndNonWindowStateEvents() {
        val stateFlow = MutableStateFlow(ServiceConnectionState())
        val coordinator = createCoordinator(stateFlow = stateFlow)

        coordinator.onConnected()
        coordinator.onEvent(
            AccessibilitySessionCoordinator.WINDOW_STATE_CHANGED_EVENT_TYPE,
            "com.switchr.app",
        )
        assertNull(stateFlow.value.lastForegroundPackage)

        coordinator.onEvent(
            AccessibilitySessionCoordinator.WINDOW_STATE_CHANGED_EVENT_TYPE,
            "   ",
        )
        assertNull(stateFlow.value.lastForegroundPackage)

        coordinator.onEvent(
            AccessibilitySessionCoordinator.WINDOW_STATE_CHANGED_EVENT_TYPE,
            null,
        )
        assertNull(stateFlow.value.lastForegroundPackage)

        // TYPE_WINDOWS_CHANGED (0x00400000) must not overwrite lastForegroundPackage
        coordinator.onEvent(0x00400000, "com.android.systemui")
        assertNull(stateFlow.value.lastForegroundPackage)
    }

    @Test
    fun companionObjectHoldsZeroContextServiceOrViewReferences() {
        val staticFields = SwitchrAccessibilityService::class.java.declaredFields
            .filter { Modifier.isStatic(it.modifiers) }
        val forbiddenTypes = listOf(
            Context::class.java,
            SwitchrAccessibilityService::class.java,
            View::class.java,
        )

        for (field in staticFields) {
            for (forbidden in forbiddenTypes) {
                assertFalse(
                    "Static/companion field ${field.name} must not retain ${forbidden.simpleName}",
                    forbidden.isAssignableFrom(field.type),
                )
            }
        }
    }
}
