package com.switchr.app.service

import com.switchr.app.model.AppProfileKey
import com.switchr.app.privileged.PrivilegedCapabilityState
import com.switchr.app.privileged.PrivilegedController
import com.switchr.app.privileged.RunningTasksSnapshot
import com.switchr.app.privileged.ShizukuBackendKind
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DebugTraceBufferTest {

    @Test
    fun disabledRingBufferAndHubPerformZeroAllocationsAndSkipLambdas() {
        val ring = DebugTraceRingBuffer()
        assertFalse(ring.enabled)
        assertNull(ring.record(100L, DebugTraceEventKind.WIN_EVENT, "ignored"))

        var lambdaEvaluated = false
        val lazyEntry = ring.recordLazy(
            uptimeMsProvider = {
                lambdaEvaluated = true
                100L
            },
            kind = DebugTraceEventKind.GESTURE_DOWN,
            messageBuilder = {
                lambdaEvaluated = true
                "should never build"
            },
        )
        assertNull(lazyEntry)
        assertFalse(lambdaEvaluated)

        val snap = ring.snapshot()
        assertFalse(snap.enabled)
        assertTrue(snap.entries.isEmpty())
        assertEquals(0L, snap.totalRecordedCount)
        assertEquals(0L, snap.droppedCount)

        val hub = DebugTraceHub()
        assertFalse(hub.isEnabled)
        assertNull(hub.record(200L, DebugTraceEventKind.SHIZUKU_4B, "ignored"))
        assertNull(
            hub.recordLazy(
                uptimeMsProvider = {
                    lambdaEvaluated = true
                    200L
                },
                kind = DebugTraceEventKind.GESTURE_END,
                messageBuilder = {
                    lambdaEvaluated = true
                    "still ignored"
                },
            ),
        )
        assertFalse(lambdaEvaluated)
        assertTrue(hub.stateFlow.value.entries.isEmpty())
        assertEquals(0L, hub.stateFlow.value.totalRecordedCount)
    }

    @Test
    fun circularCapacityTracksDroppedCountAndPreservesNewestEntries() {
        val hub = DebugTraceHub(capacity = 100)
        val enabledSnap = hub.setEnabled(true)
        assertTrue(enabledSnap.enabled)
        assertTrue(hub.stateFlow.value.enabled)

        for (i in 1..145) {
            val recorded = hub.record(
                uptimeMs = i * 10L,
                kind = DebugTraceEventKind.WIN_EVENT,
                message = "event-$i",
            )
            assertEquals(i.toLong(), recorded?.sequenceId)
        }

        val snap = hub.stateFlow.value
        assertEquals(100, snap.entries.size)
        assertEquals(145L, snap.totalRecordedCount)
        assertEquals(45L, snap.droppedCount)
        assertEquals(46L, snap.entries.first().sequenceId)
        assertEquals("event-46", snap.entries.first().message)
        assertEquals(145L, snap.entries.last().sequenceId)
        assertEquals("event-145", snap.entries.last().message)
    }

    @Test
    fun disablingPreservesCapturedEntriesForCopyWhileBlockingNewRecordsAndClearResets() {
        val hub = DebugTraceHub()
        hub.setEnabled(true)
        hub.record(10L, DebugTraceEventKind.WIN_EVENT, "first")
        hub.record(20L, DebugTraceEventKind.SHIZUKU_4B, "second")
        hub.record(30L, DebugTraceEventKind.GESTURE_DOWN, "third")

        val disabledSnap = hub.setEnabled(false)
        assertFalse(disabledSnap.enabled)
        assertEquals(3, disabledSnap.entries.size)
        assertEquals(3L, disabledSnap.totalRecordedCount)
        assertEquals(0L, disabledSnap.droppedCount)

        // New event while disabled is blocked without altering preserved trace
        assertNull(hub.record(40L, DebugTraceEventKind.GESTURE_END, "blocked"))
        assertEquals(3, hub.stateFlow.value.entries.size)
        assertEquals(3L, hub.stateFlow.value.totalRecordedCount)

        val plain = hub.stateFlow.value.formatPlainText()
        assertTrue(plain.contains("enabled=false | buffered=3 | total=3 | dropped=0"))
        assertTrue(plain.contains("#1 [+10ms] [WIN_EVENT] first"))
        assertTrue(plain.contains("#3 [+30ms] [GESTURE_DOWN] third"))

        // Clear resets entries, sequenceId, totalRecordedCount, and droppedCount while preserving enabled flag
        val cleared = hub.clear()
        assertFalse(cleared.enabled)
        assertTrue(cleared.entries.isEmpty())
        assertEquals(0L, cleared.totalRecordedCount)
        assertEquals(0L, cleared.droppedCount)
        assertEquals(
            "Switchr Debug Trace [enabled=false | buffered=0 | total=0 | dropped=0]\n(empty)",
            cleared.formatPlainText(),
        )

        // Re-enable and verify sequence restarts cleanly at #1
        hub.setEnabled(true)
        val afterClear = hub.record(50L, DebugTraceEventKind.WIN_EVENT, "restarted")
        assertEquals(1L, afterClear?.sequenceId)
        assertEquals(1L, hub.stateFlow.value.totalRecordedCount)
    }

    @Test
    fun concurrentWritersReadersAndTogglePreserveMonotonicStateFlowAndRingInvariants() {
        val hub = DebugTraceHub(capacity = 50)
        hub.setEnabled(true)

        val threadCount = 6
        val writesPerThread = 200
        val pool = Executors.newFixedThreadPool(threadCount + 2)
        val startLatch = CountDownLatch(1)
        val doneLatch = CountDownLatch(threadCount + 2)
        val failure = AtomicReference<Throwable?>(null)
        val observedToggleFlips = AtomicInteger(0)

        for (t in 0 until threadCount) {
            pool.execute {
                try {
                    startLatch.await()
                    val kind = DebugTraceEventKind.entries[t % DebugTraceEventKind.entries.size]
                    for (i in 0 until writesPerThread) {
                        hub.record(
                            uptimeMs = (t * 1000 + i).toLong(),
                            kind = kind,
                            message = "t$t-$i",
                        )
                    }
                } catch (e: Throwable) {
                    failure.compareAndSet(null, e)
                } finally {
                    doneLatch.countDown()
                }
            }
        }

        // Concurrent snapshot & stateFlow reader checking strict monotonic sequenceIds and ring equation
        pool.execute {
            try {
                startLatch.await()
                repeat(400) {
                    val flowSnap = hub.stateFlow.value
                    assertEquals(
                        flowSnap.entries.size.toLong() + flowSnap.droppedCount,
                        flowSnap.totalRecordedCount,
                    )
                    for (idx in 1 until flowSnap.entries.size) {
                        assertTrue(
                            "sequenceIds in StateFlow must be strictly increasing",
                            flowSnap.entries[idx].sequenceId > flowSnap.entries[idx - 1].sequenceId,
                        )
                    }
                    val directSnap = hub.snapshot()
                    assertEquals(
                        directSnap.entries.size.toLong() + directSnap.droppedCount,
                        directSnap.totalRecordedCount,
                    )
                }
            } catch (e: Throwable) {
                failure.compareAndSet(null, e)
            } finally {
                doneLatch.countDown()
            }
        }

        // Concurrent re-affirming setEnabled(true) interleaved with writes
        pool.execute {
            try {
                startLatch.await()
                repeat(100) {
                    hub.setEnabled(true)
                    observedToggleFlips.incrementAndGet()
                }
            } catch (e: Throwable) {
                failure.compareAndSet(null, e)
            } finally {
                doneLatch.countDown()
            }
        }

        startLatch.countDown()
        assertTrue(doneLatch.await(15, TimeUnit.SECONDS))
        pool.shutdownNow()
        assertNull(failure.get())
        assertEquals(100, observedToggleFlips.get())

        val finalSnap = hub.stateFlow.value
        val expectedTotal = (threadCount * writesPerThread).toLong()
        assertEquals(expectedTotal, finalSnap.totalRecordedCount)
        assertEquals(50, finalSnap.entries.size)
        assertEquals(expectedTotal - 50L, finalSnap.droppedCount)
        assertEquals(expectedTotal, finalSnap.entries.last().sequenceId)
        for (idx in 1 until finalSnap.entries.size) {
            assertTrue(finalSnap.entries[idx].sequenceId > finalSnap.entries[idx - 1].sequenceId)
        }
    }

    @Test
    fun validationDefensiveImmutabilityAndNewlineSanitizationCounterexamples() {
        for (badCap in listOf(0, -5, DebugTraceRingBuffer.MAX_CAPACITY + 1)) {
            assertThrowsIllegalArgument("capacity=$badCap") {
                DebugTraceRingBuffer(badCap)
            }
        }
        assertThrowsIllegalArgument("sequenceId=0") {
            DebugTraceEntry(0L, 10L, DebugTraceEventKind.WIN_EVENT, "bad")
        }
        assertThrowsIllegalArgument("sequenceId=-1") {
            DebugTraceEntry(-1L, 10L, DebugTraceEventKind.WIN_EVENT, "bad")
        }
        assertThrowsIllegalArgument("uptimeMs=-1") {
            DebugTraceEntry(1L, -1L, DebugTraceEventKind.WIN_EVENT, "bad")
        }
        assertThrowsIllegalArgument("totalRecordedCount=-1") {
            DebugTraceSnapshot(totalRecordedCount = -1L)
        }
        assertThrowsIllegalArgument("droppedCount=-1") {
            DebugTraceSnapshot(droppedCount = -1L)
        }

        // Mutating an external list passed to DebugTraceSnapshot must not affect snapshot.entries
        val externalList = mutableListOf(
            DebugTraceEntry(1L, 5L, DebugTraceEventKind.WIN_EVENT, "alpha"),
        )
        val snap = DebugTraceSnapshot(
            enabled = true,
            entries = externalList,
            totalRecordedCount = 1L,
            droppedCount = 0L,
        )
        externalList.add(DebugTraceEntry(2L, 6L, DebugTraceEventKind.GESTURE_END, "tampered"))
        assertEquals(1, snap.entries.size)
        assertEquals("alpha", snap.entries.single().message)
        assertEquals(snap, snap.copy())
        assertNotEquals(snap, snap.copy(enabled = false))

        // Sanitization of CR/LF inside recorded message + negative uptime clamped to 0
        val ring = DebugTraceRingBuffer(capacity = 10)
        ring.setEnabled(true)
        val recorded = ring.record(
            uptimeMs = -25L,
            kind = DebugTraceEventKind.GESTURE_DOWN,
            message = "  line1\nline2\r\nline3  ",
        )!!
        assertEquals(0L, recorded.uptimeMs)
        assertFalse(recorded.message.contains('\n'))
        assertFalse(recorded.message.contains('\r'))
        assertEquals("line1 line2  line3", recorded.message)
        assertEquals("#1 [+0ms] [GESTURE_DOWN] line1 line2  line3", recorded.formatLine())
    }

    @Test
    fun tracingPrivilegedControllerDeduplicatesPerProfileAndFormatsUserToken() {
        val hub = DebugTraceHub(capacity = 20).apply { setEnabled(true) }
        val tracer = ServiceDebugTracer(
            hub = hub,
            clock = { 500L },
            logSink = {},
            isSessionValid = { true },
        )
        var nextSnap = RunningTasksSnapshot(
            runningPackages = setOf("com.slack"),
            topTaskPackage = "com.slack",
            isTopTaskVisible = true,
            runningApps = setOf(AppProfileKey("com.slack", 0)),
            topTaskUserId = 0,
        )
        val delegate = object : PrivilegedController {
            override val capabilityState: PrivilegedCapabilityState = PrivilegedCapabilityState.ShizukuReady
            override val isForceCloseSupported: Boolean = true
            override fun launchApp(packageName: String) = throw UnsupportedOperationException()
            override fun launchAppAdjacent(packageName: String) = throw UnsupportedOperationException()
            override fun queryRunningPackages(): Set<String> = nextSnap.runningPackages
            override fun queryRunningTasksSnapshot(): RunningTasksSnapshot = nextSnap
            override fun closeApp(packageName: String, taskId: Int?) = throw UnsupportedOperationException()
        }
        val tracing = TracingPrivilegedController(
            delegate = delegate,
            activeBackendProvider = { ShizukuBackendKind.BINDER },
            tracer = tracer,
        )

        tracing.queryRunningTasksSnapshot()
        // Switching active foreground from (com.slack, 0) to (com.slack, 10) MUST emit a new trace entry!
        nextSnap = nextSnap.copy(
            runningApps = setOf(AppProfileKey("com.slack", 10)),
            topTaskUserId = 10,
        )
        tracing.queryRunningTasksSnapshot()

        val messages = hub.snapshot().entries.map { it.message }
        assertEquals(2, messages.size)
        assertTrue(messages[0].contains("topTask=com.slack "))
        assertTrue(messages[1].contains("topTask=com.slack@u10 "))
    }

    @Test
    fun recordWinEventIncludesSanitizedClassNameAndRejectsPiiCounterexamples() {
        val hub = DebugTraceHub(capacity = 20).apply { setEnabled(true) }
        val tracer = ServiceDebugTracer(
            hub = hub,
            clock = { 900L },
            logSink = {},
            isSessionValid = { true },
        )

        val maxLenValid = "a".repeat(128)
        val tooLongInvalid = "a".repeat(129)
        assertEquals(maxLenValid, sanitizeDiagnosticClassName("  $maxLenValid  "))
        assertNull(sanitizeDiagnosticClassName(tooLongInvalid))
        assertNull(sanitizeDiagnosticClassName(null))
        assertNull(sanitizeDiagnosticClassName("   "))
        assertNull(sanitizeDiagnosticClassName("com.foo Bar"))
        assertNull(sanitizeDiagnosticClassName("com.foo\nBar"))
        assertNull(sanitizeDiagnosticClassName("com.foo:123"))
        assertNull(sanitizeDiagnosticClassName("user@example.com"))
        assertNull(sanitizeDiagnosticClassName("com.foo/Bar"))

        // Valid class name <= 128 chars emits cls=...
        tracer.recordWinEvent(
            eventPackageName = "com.google.android.googlequicksearchbox",
            eventWindowId = 42,
            matchedWindowKind = com.switchr.app.trigger.WindowKind.APPLICATION,
            prevForeground = "com.whatsapp",
            nextForeground = "com.google.android.apps.bard",
            reason = "accepted_app",
            eventClassName = "com.google.android.apps.search.assistant.surfaces.voice.robin.RobinActivity\$Inner_1",
        )
        // Null class name preserves exact 6 space-separated fields without cls=
        tracer.recordWinEvent(
            eventPackageName = "com.whatsapp",
            eventWindowId = 10,
            matchedWindowKind = com.switchr.app.trigger.WindowKind.APPLICATION,
            prevForeground = null,
            nextForeground = "com.whatsapp",
            reason = "accepted_app",
            eventClassName = null,
        )
        // Counterexamples: spaces, newline, colon, PII, 129 chars omit cls= completely
        for (badCls in listOf(
            "Bad Activity",
            "Line1\nLine2",
            "pkg:secret_title",
            "alice@corp.com?q=secret",
            tooLongInvalid,
        )) {
            tracer.recordWinEvent(
                eventPackageName = "com.google.android.googlequicksearchbox",
                eventWindowId = 43,
                matchedWindowKind = com.switchr.app.trigger.WindowKind.APPLICATION,
                prevForeground = "com.whatsapp",
                nextForeground = "com.google.android.googlequicksearchbox",
                reason = "accepted_app",
                eventClassName = badCls,
            )
        }

        val entries = hub.snapshot().entries
        assertEquals(7, entries.size)
        assertTrue(
            entries[0].message.endsWith(
                "cls=com.google.android.apps.search.assistant.surfaces.voice.robin.RobinActivity\$Inner_1",
            ),
        )
        assertFalse(entries[1].message.contains("cls="))
        assertEquals(6, entries[1].message.split(' ').size)
        for (idx in 2 until entries.size) {
            assertFalse("Entry $idx must omit rejected cls=", entries[idx].message.contains("cls="))
            assertEquals("Entry $idx must preserve 6 fields", 6, entries[idx].message.split(' ').size)
        }
    }

    private fun assertThrowsIllegalArgument(caseName: String, block: () -> Unit) {
        try {
            block()
            throw AssertionError("Expected IllegalArgumentException for: $caseName")
        } catch (_: IllegalArgumentException) {
            // Expected
        }
    }
}
