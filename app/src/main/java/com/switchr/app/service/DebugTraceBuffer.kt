package com.switchr.app.service

import com.switchr.app.model.EdgeSide
import com.switchr.app.privileged.PrivilegedController
import com.switchr.app.privileged.RunningTasksSnapshot
import com.switchr.app.privileged.ShizukuBackendKind
import com.switchr.app.render.GestureDownTracePayload
import com.switchr.app.render.GestureEndTraceOutcome
import com.switchr.app.render.SwitcherGestureTraceSink
import com.switchr.app.trigger.EdgeRole
import com.switchr.app.trigger.WindowKind
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

enum class DebugTraceEventKind {
    WIN_EVENT,
    SHIZUKU_4B,
    GESTURE_DOWN,
    GESTURE_END,
}

data class DebugTraceEntry(
    val sequenceId: Long,
    val uptimeMs: Long,
    val kind: DebugTraceEventKind,
    val message: String,
) {
    init {
        require(sequenceId > 0L) { "sequenceId ($sequenceId) must be > 0" }
        require(uptimeMs >= 0L) { "uptimeMs ($uptimeMs) must be >= 0" }
    }

    fun formatLine(): String =
        "#$sequenceId [+${uptimeMs}ms] [${kind.name}] $message"
}

/**
 * Immutable snapshot of the in-memory debug trace buffer with defensive list copying.
 */
class DebugTraceSnapshot private constructor(
    val enabled: Boolean,
    val entries: List<DebugTraceEntry>,
    val totalRecordedCount: Long,
    val droppedCount: Long,
) {
    init {
        require(totalRecordedCount >= 0L) {
            "totalRecordedCount ($totalRecordedCount) must be >= 0"
        }
        require(droppedCount >= 0L) {
            "droppedCount ($droppedCount) must be >= 0"
        }
    }

    fun copy(
        enabled: Boolean = this.enabled,
        entries: List<DebugTraceEntry> = this.entries,
        totalRecordedCount: Long = this.totalRecordedCount,
        droppedCount: Long = this.droppedCount,
    ): DebugTraceSnapshot = invoke(
        enabled = enabled,
        entries = entries,
        totalRecordedCount = totalRecordedCount,
        droppedCount = droppedCount,
    )

    operator fun component1(): Boolean = enabled
    operator fun component2(): List<DebugTraceEntry> = entries
    operator fun component3(): Long = totalRecordedCount
    operator fun component4(): Long = droppedCount

    fun formatPlainText(): String {
        val header =
            "Switchr Debug Trace [enabled=$enabled | buffered=${entries.size} | " +
                "total=$totalRecordedCount | dropped=$droppedCount]"
        if (entries.isEmpty()) {
            return "$header\n(empty)"
        }
        val sb = StringBuilder(header.length + entries.size * 96)
        sb.append(header)
        for (i in 0 until entries.size) {
            sb.append('\n').append(entries[i].formatLine())
        }
        return sb.toString()
    }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is DebugTraceSnapshot) return false
        return enabled == other.enabled &&
            entries == other.entries &&
            totalRecordedCount == other.totalRecordedCount &&
            droppedCount == other.droppedCount
    }

    override fun hashCode(): Int {
        var result = enabled.hashCode()
        result = 31 * result + entries.hashCode()
        result = 31 * result + totalRecordedCount.hashCode()
        result = 31 * result + droppedCount.hashCode()
        return result
    }

    override fun toString(): String =
        "DebugTraceSnapshot(enabled=$enabled, entries=$entries, " +
            "totalRecordedCount=$totalRecordedCount, droppedCount=$droppedCount)"

    companion object {
        operator fun invoke(
            enabled: Boolean = false,
            entries: List<DebugTraceEntry> = emptyList(),
            totalRecordedCount: Long = 0L,
            droppedCount: Long = 0L,
        ): DebugTraceSnapshot = DebugTraceSnapshot(
            enabled = enabled,
            entries = java.util.List.copyOf(entries),
            totalRecordedCount = totalRecordedCount,
            droppedCount = droppedCount,
        )
    }
}

/**
 * Pure JVM bounded thread-safe circular buffer with O(1) @Volatile fast-path skip when disabled.
 */
class DebugTraceRingBuffer(
    val capacity: Int = DEFAULT_CAPACITY,
) {
    init {
        require(capacity in 1..MAX_CAPACITY) {
            "capacity ($capacity) must be in 1..$MAX_CAPACITY"
        }
    }

    @Volatile
    var enabled: Boolean = false
        private set

    private val lock = Any()
    private val buffer = arrayOfNulls<DebugTraceEntry>(capacity)
    private var head: Int = 0
    private var size: Int = 0
    private var nextSequenceId: Long = 1L
    private var totalRecordedCount: Long = 0L
    private var droppedCount: Long = 0L

    fun record(
        uptimeMs: Long,
        kind: DebugTraceEventKind,
        message: String,
    ): DebugTraceEntry? {
        if (!enabled) return null
        synchronized(lock) {
            if (!enabled) return null
            val safeUptime = uptimeMs.coerceAtLeast(0L)
            val sanitizedMessage = message
                .replace('\r', ' ')
                .replace('\n', ' ')
                .trim()
            val entry = DebugTraceEntry(
                sequenceId = nextSequenceId++,
                uptimeMs = safeUptime,
                kind = kind,
                message = sanitizedMessage,
            )
            totalRecordedCount++
            if (size < capacity) {
                val tail = (head + size) % capacity
                buffer[tail] = entry
                size++
            } else {
                buffer[head] = entry
                head = (head + 1) % capacity
                droppedCount++
            }
            return entry
        }
    }

    inline fun recordLazy(
        uptimeMsProvider: () -> Long,
        kind: DebugTraceEventKind,
        messageBuilder: () -> String,
    ): DebugTraceEntry? {
        if (!enabled) return null
        return record(uptimeMsProvider(), kind, messageBuilder())
    }

    fun setEnabled(newEnabled: Boolean): DebugTraceSnapshot = synchronized(lock) {
        enabled = newEnabled
        snapshotLocked()
    }

    fun clear(): DebugTraceSnapshot = synchronized(lock) {
        buffer.fill(null)
        head = 0
        size = 0
        nextSequenceId = 1L
        totalRecordedCount = 0L
        droppedCount = 0L
        snapshotLocked()
    }

    fun snapshot(): DebugTraceSnapshot = synchronized(lock) {
        snapshotLocked()
    }

    private fun snapshotLocked(): DebugTraceSnapshot {
        val list = ArrayList<DebugTraceEntry>(size)
        for (i in 0 until size) {
            val entry = buffer[(head + i) % capacity]
            if (entry != null) {
                list.add(entry)
            }
        }
        return DebugTraceSnapshot(
            enabled = enabled,
            entries = list,
            totalRecordedCount = totalRecordedCount,
            droppedCount = droppedCount,
        )
    }

    companion object {
        const val DEFAULT_CAPACITY: Int = 100
        const val MAX_CAPACITY: Int = 1_000
    }
}

/**
 * Linearizable StateFlow hub coordinating ring-buffer updates and UI snapshot publication.
 */
class DebugTraceHub(
    capacity: Int = DebugTraceRingBuffer.DEFAULT_CAPACITY,
) {
    private val hubLock = Any()
    private val ringBuffer = DebugTraceRingBuffer(capacity)
    private val mutableState = MutableStateFlow(DebugTraceSnapshot())
    val stateFlow: StateFlow<DebugTraceSnapshot> = mutableState.asStateFlow()

    val isEnabled: Boolean
        get() = ringBuffer.enabled

    fun record(
        uptimeMs: Long,
        kind: DebugTraceEventKind,
        message: String,
    ): DebugTraceEntry? {
        if (!ringBuffer.enabled) return null
        synchronized(hubLock) {
            val entry = ringBuffer.record(uptimeMs, kind, message) ?: return null
            mutableState.value = ringBuffer.snapshot()
            return entry
        }
    }

    inline fun recordLazy(
        uptimeMsProvider: () -> Long,
        kind: DebugTraceEventKind,
        messageBuilder: () -> String,
    ): DebugTraceEntry? {
        if (!isEnabled) return null
        return record(uptimeMsProvider(), kind, messageBuilder())
    }

    fun setEnabled(enabled: Boolean): DebugTraceSnapshot = synchronized(hubLock) {
        val snap = ringBuffer.setEnabled(enabled)
        mutableState.value = snap
        snap
    }

    fun clear(): DebugTraceSnapshot = synchronized(hubLock) {
        val snap = ringBuffer.clear()
        mutableState.value = snap
        snap
    }

    fun snapshot(): DebugTraceSnapshot = synchronized(hubLock) {
        ringBuffer.snapshot()
    }
}

private const val MAX_DIAGNOSTIC_CLASS_NAME_LENGTH: Int = 128

internal fun sanitizeDiagnosticClassName(raw: String?): String? {
    val trimmed = raw?.trim() ?: return null
    if (trimmed.isEmpty() || trimmed.length > MAX_DIAGNOSTIC_CLASS_NAME_LENGTH) return null
    for (i in 0 until trimmed.length) {
        val ch = trimmed[i]
        val allowed = (ch in 'A'..'Z') ||
            (ch in 'a'..'z') ||
            (ch in '0'..'9') ||
            ch == '_' ||
            ch == '.' ||
            ch == '$'
        if (!allowed) return null
    }
    return trimmed
}

/**
 * Pure JVM session-scoped debug tracer bridging AccessibilityService events, Shizuku 4B updates,
 * and SwitcherStateMachine gesture diagnostics into [DebugTraceHub] and an injectable log sink.
 */
internal class ServiceDebugTracer(
    private val hub: DebugTraceHub,
    private val clock: () -> Long,
    private val logSink: (String) -> Unit = {},
    private val isSessionValid: () -> Boolean = { true },
) : SwitcherGestureTraceSink {

    override val isEnabled: Boolean
        get() = hub.isEnabled && isSessionValid()

    fun recordWinEvent(
        eventPackageName: String?,
        eventWindowId: Int,
        matchedWindowKind: WindowKind?,
        prevForeground: String?,
        nextForeground: String?,
        reason: String,
        eventClassName: String? = null,
    ) {
        emit(DebugTraceEventKind.WIN_EVENT) {
            val cls = sanitizeDiagnosticClassName(eventClassName)
            val clsSuffix = if (cls != null) " cls=$cls" else ""
            "pkg=${eventPackageName ?: "null"} winId=$eventWindowId " +
                "kind=${matchedWindowKind?.name ?: "NONE"} " +
                "prev=${prevForeground ?: "null"} next=${nextForeground ?: "null"} " +
                "reason=$reason$clsSuffix"
        }
    }

    fun recordShizuku4b(
        topTaskPackage: String?,
        runningCount: Int,
        backend: ShizukuBackendKind,
    ) {
        emit(DebugTraceEventKind.SHIZUKU_4B) {
            "topTask=${topTaskPackage ?: "null"} runningCount=$runningCount backend=${backend.name}"
        }
    }

    fun recordGestureDown(payload: GestureDownTracePayload) {
        emit(DebugTraceEventKind.GESTURE_DOWN) {
            "edge=${payload.edge.name} role=${payload.role.name} " +
                "tier1=${payload.tier1Foreground ?: "null"} " +
                "tier2=${payload.tier2ShizukuTopTask ?: "null"} " +
                "snapFg=${payload.snapshotForeground ?: "null"} " +
                "effFg=${payload.effectiveForeground ?: "null"} " +
                "home=${payload.originIsHome} stale=${payload.quickSwitchIsStale} " +
                "selIdx=${payload.selectedIndex} offered=${payload.offeredPackage ?: "null"} " +
                "top4=[${payload.top4Items.joinToString(", ")}]"
        }
    }

    fun recordGestureEnd(
        edge: EdgeSide,
        role: EdgeRole,
        outcome: GestureEndTraceOutcome,
    ) {
        emit(DebugTraceEventKind.GESTURE_END) {
            "edge=${edge.name} role=${role.name} outcome=${outcome.formatToken()}"
        }
    }

    override fun onGestureDown(payload: GestureDownTracePayload) {
        recordGestureDown(payload)
    }

    override fun onGestureEnd(
        edge: EdgeSide,
        role: EdgeRole,
        outcome: GestureEndTraceOutcome,
    ) {
        recordGestureEnd(edge, role, outcome)
    }

    private inline fun emit(
        kind: DebugTraceEventKind,
        messageBuilder: () -> String,
    ) {
        if (!isEnabled) return
        val entry = hub.record(clock(), kind, messageBuilder()) ?: return
        logSink(entry.formatLine())
    }
}

/**
 * Pure JVM decorator over [PrivilegedController] that traces Shizuku 4B snapshot transitions
 * with deduplication and zero overhead when tracing is disabled.
 */
internal class TracingPrivilegedController(
    private val delegate: PrivilegedController,
    private val activeBackendProvider: () -> ShizukuBackendKind,
    private val tracer: ServiceDebugTracer,
) : PrivilegedController by delegate {

    private data class Shizuku4bTraceKey(
        val topTaskApp: com.switchr.app.model.AppProfileKey?,
        val runningApps: Set<com.switchr.app.model.AppProfileKey>,
        val activeBackend: ShizukuBackendKind,
    )

    private val traceKeyLock = Any()

    @Volatile
    private var lastTracedKey: Shizuku4bTraceKey? = null

    override fun queryRunningTasksSnapshot(): RunningTasksSnapshot {
        val snap = delegate.queryRunningTasksSnapshot()
        if (!tracer.isEnabled) {
            synchronized(traceKeyLock) {
                lastTracedKey = null
            }
            return snap
        }
        val backend = activeBackendProvider()
        val key = Shizuku4bTraceKey(
            topTaskApp = snap.topTaskApp,
            runningApps = snap.runningApps,
            activeBackend = backend,
        )
        val shouldEmit = synchronized(traceKeyLock) {
            if (key != lastTracedKey) {
                lastTracedKey = key
                true
            } else {
                false
            }
        }
        if (shouldEmit) {
            tracer.recordShizuku4b(
                topTaskPackage = snap.topTaskApp?.toDiagnosticToken(),
                runningCount = snap.runningApps.size,
                backend = backend,
            )
        }
        return snap
    }

    fun onCapabilityLeftReady(backend: ShizukuBackendKind) {
        synchronized(traceKeyLock) {
            lastTracedKey = null
        }
        if (tracer.isEnabled) {
            tracer.recordShizuku4b(
                topTaskPackage = null,
                runningCount = 0,
                backend = backend,
            )
        }
    }
}
