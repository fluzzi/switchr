package com.switchr.app.privileged

import com.switchr.app.model.AppProfileKey
import com.switchr.app.model.HostedAppIdentityResolver
import com.switchr.app.model.WebApkIdentityResolver
import java.lang.reflect.InvocationTargetException
import java.util.IdentityHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Pure JVM validator rejecting shell metacharacters, flags, whitespace, and malformed tokens
 * before any privileged Binder or argv command execution.
 */
object PackageTokenValidator {
    private const val MAX_TOKEN_LENGTH = 255
    private val PACKAGE_NAME_REGEX = Regex("^[a-zA-Z][a-zA-Z0-9_]*(\\.[a-zA-Z0-9_]+)+$")
    private val CLASS_NAME_REGEX = Regex("^[a-zA-Z0-9_.\\$]+$")

    fun isValidPackageName(value: String): Boolean {
        if (value.isEmpty() || value.length > MAX_TOKEN_LENGTH || value.startsWith("-")) {
            return false
        }
        for (i in value.indices) {
            val ch = value[i]
            if (ch.isWhitespace() || ch.isISOControl()) return false
        }
        return PACKAGE_NAME_REGEX.matches(value)
    }

    fun isValidClassName(value: String): Boolean {
        if (value.isEmpty() || value.length > MAX_TOKEN_LENGTH || value.startsWith("-")) {
            return false
        }
        for (i in value.indices) {
            val ch = value[i]
            if (ch.isWhitespace() || ch.isISOControl()) return false
        }
        return CLASS_NAME_REGEX.matches(value)
    }
}

class ShizukuHiddenApiRestrictedException(
    message: String,
    cause: Throwable? = null,
) : RuntimeException(message, cause)

class ShizukuDeadBinderException(
    message: String,
    cause: Throwable? = null,
) : RuntimeException(message, cause)

class ShizukuRemoteExecutionException(
    message: String,
    cause: Throwable? = null,
) : RuntimeException(message, cause)

fun interface PrivilegedClock {
    fun nowUptimeMs(): Long
}

data class ResolvedComponentTarget(
    val packageName: String,
    val activityClassName: String,
    val userId: Int = AppProfileKey.PERSONAL_USER_ID,
) {
    init {
        require(packageName.isNotBlank()) { "packageName must not be blank" }
        require(activityClassName.isNotBlank()) { "activityClassName must not be blank" }
        require(userId >= 0) { "userId must be >= 0" }
    }
}

data class ObservedRunningTask(
    val taskId: Int,
    val packageName: String,
    val isVisible: Boolean = true,
    val hasLiveActivities: Boolean = true,
    val userId: Int = AppProfileKey.PERSONAL_USER_ID,
    val topActivityIsWebApkHost: Boolean = false,
    val topActivityIsHostedStub: Boolean = false,
    val topActivityIsExplicitHostOwn: Boolean = false,
) {
    init {
        require(taskId >= 0) { "taskId ($taskId) must be >= 0" }
        require(packageName.isNotBlank()) { "packageName must not be blank" }
        require(userId >= 0) { "userId ($userId) must be >= 0" }
    }
}

data class ShellCommandResult(
    val exitCode: Int,
    val stdout: String,
    val stderr: String = "",
    val timedOut: Boolean = false,
)

interface ShizukuRuntimeGateway {
    fun isShizukuInstalled(): Boolean

    fun pingBinder(): Boolean

    fun isPermissionGranted(): Boolean

    fun requestPermission(requestCode: Int): Boolean

    fun resolveLaunchComponent(packageName: String): ResolvedComponentTarget?

    fun resolveLaunchComponent(
        packageName: String,
        userId: Int,
        preferredActivityName: String? = null,
    ): ResolvedComponentTarget? = if (userId == AppProfileKey.PERSONAL_USER_ID) {
        resolveLaunchComponent(packageName)
    } else {
        null
    }
}

interface ShizukuBinderPort {
    fun startActivityPrivileged(
        target: ResolvedComponentTarget,
        adjacent: Boolean,
    ): Int

    fun startActivityPrivileged(
        target: ResolvedComponentTarget,
        adjacent: Boolean,
        transitionMode: AppLaunchTransitionMode,
    ): Int = startActivityPrivileged(target, adjacent)

    fun getRunningTasks(maxTasks: Int): List<ObservedRunningTask>

    fun forceStopPackage(packageName: String): Boolean

    fun forceStopPackage(
        packageName: String,
        userId: Int,
    ): Boolean = if (userId == AppProfileKey.PERSONAL_USER_ID) {
        forceStopPackage(packageName)
    } else {
        throw ShizukuHiddenApiRestrictedException("forceStopPackage(userId) unavailable on legacy binder port")
    }

    fun removeTask(taskId: Int): Boolean
}

interface ShizukuShellPort {
    fun executeCommand(
        argv: List<String>,
        timeoutMs: Long,
    ): ShellCommandResult
}

interface PrivilegedConfigPersistenceStore {
    suspend fun readConfig(): PrivilegedConfig

    suspend fun writeConfig(config: PrivilegedConfig)
}

/**
 * Mutex-serialized repository for opt-in [PrivilegedConfig] enforcing hydrate-before-write
 * and atomic rollback on persistence errors.
 */
class PrivilegedConfigRepository(
    private val persistence: PrivilegedConfigPersistenceStore,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val onConfigApplied: (PrivilegedConfig) -> Unit = {},
    private val onPersistenceHealthChanged: (isHydrated: Boolean, isDegraded: Boolean) -> Unit = { _, _ -> },
    private val onErrorLogger: (String, Exception) -> Unit = { _, _ -> },
) {
    private val stateMutex = Mutex()
    private val mutableState = MutableStateFlow(PrivilegedConfig())
    val state: StateFlow<PrivilegedConfig> = mutableState.asStateFlow()

    private var isHydrated: Boolean = false
    private var isPersistenceDegraded: Boolean = false
    private var committedConfig: PrivilegedConfig = PrivilegedConfig()
    private var lastPersistenceError: String? = null

    suspend fun hydrate(): PrivilegedConfig = withContext(ioDispatcher) {
        stateMutex.withLock {
            ensureHydratedLocked()
            committedConfig
        }
    }

    suspend fun setShizukuEnabled(enabled: Boolean): PrivilegedConfigMutationResult =
        updateConfig { it.copy(shizukuEnabled = enabled) }

    suspend fun updateConfig(
        transform: (PrivilegedConfig) -> PrivilegedConfig,
    ): PrivilegedConfigMutationResult = withContext(ioDispatcher) {
        stateMutex.withLock {
            if (!ensureHydratedLocked()) {
                return@withLock PrivilegedConfigMutationResult.PersistenceFailed(
                    lastPersistenceError ?: "hydration_read_failed",
                )
            }
            val candidate = transform(committedConfig)
            if (candidate == committedConfig && !isPersistenceDegraded) {
                onConfigApplied(committedConfig)
                return@withLock PrivilegedConfigMutationResult.Committed
            }
            return@withLock try {
                persistence.writeConfig(candidate)
                committedConfig = candidate
                mutableState.value = candidate
                isPersistenceDegraded = false
                lastPersistenceError = null
                onConfigApplied(candidate)
                onPersistenceHealthChanged(true, false)
                PrivilegedConfigMutationResult.Committed
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                val reason = e.message ?: e.javaClass.simpleName
                onErrorLogger("PrivilegedConfig persistence failed; rolled back in-memory state", e)
                lastPersistenceError = reason
                PrivilegedConfigMutationResult.PersistenceFailed(reason)
            }
        }
    }

    private suspend fun ensureHydratedLocked(): Boolean {
        if (isHydrated) return true
        return try {
            val diskConfig = persistence.readConfig()
            committedConfig = diskConfig
            mutableState.value = diskConfig
            isHydrated = true
            isPersistenceDegraded = false
            lastPersistenceError = null
            onConfigApplied(diskConfig)
            onPersistenceHealthChanged(true, false)
            true
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            val reason = e.message ?: e.javaClass.simpleName
            onErrorLogger("Failed reading PrivilegedConfig DataStore", e)
            isPersistenceDegraded = true
            lastPersistenceError = reason
            onPersistenceHealthChanged(false, true)
            false
        }
    }
}

fun interface PrivilegedSleeper {
    fun sleepMs(durationMs: Long)
}

/**
 * Opt-in fail-safe [PrivilegedController] implementing 4A (privileged launch),
 * 4B (TTL-cached running tasks snapshot), and 4C (force-stop + removeTask),
 * with O(1) @Volatile UI-safe getters, hidden-API Binder->Shell fallback, and a Circuit Breaker.
 */
class ShizukuController(
    private val standardFallback: PrivilegedController,
    private val gateway: ShizukuRuntimeGateway,
    private val binderPort: ShizukuBinderPort,
    private val shellPort: ShizukuShellPort? = null,
    private val clock: PrivilegedClock = PrivilegedClock { 0L },
    private val ownPackageName: String = "com.switchr.app",
    private val homePackagesProvider: () -> Set<String> = { emptySet() },
    private val runningTasksTtlMs: Long = DEFAULT_RUNNING_TASKS_TTL_MS,
    private val shellTimeoutMs: Long = DEFAULT_SHELL_TIMEOUT_MS,
    private val onDiagnosticsPublished: (ShizukuDiagnosticsSnapshot) -> Unit = {},
    private val onCapabilityChanged: (PrivilegedCapabilityState) -> Unit = {},
    private val onErrorLogger: (String, Throwable) -> Unit = { _, _ -> },
    private val isPostHomeBypassNeeded: (() -> Boolean)? = null,
    private val sleeper: PrivilegedSleeper = PrivilegedSleeper { ms -> if (ms > 0L) Thread.sleep(ms) },
    private val isHostedStubInstalled: (packageName: String, userId: Int) -> Boolean = { _, _ -> false },
    private val secureSettingsPort: SecureSettingsPort? = null,
    private val circuitRecoveryCooldownMs: Long = DEFAULT_CIRCUIT_RECOVERY_COOLDOWN_MS,
    private val opFailureThreshold: Int = DEFAULT_OP_FAILURE_THRESHOLD,
    private val opFailureWindowMs: Long = DEFAULT_OP_FAILURE_WINDOW_MS,
    private val opBackoffCooldownMs: Long = DEFAULT_OP_BACKOFF_COOLDOWN_MS,
) : PrivilegedController {

    private val stateLock = Any()
    private val systemBackMutationLock = Any()
    private val homeTrackerLock = Any()
    private var stateEpoch: Long = 0L
    private var runningTasksCacheEpoch: Long = 0L
    private var systemBackStateSeq: Long = 0L
    private var inFlightSuppressionWrites: Int = 0
    private var circuitAutoRecoveryEligible: Boolean = true
    private var hasCircuitProbeTimestamp: Boolean = false
    private var lastCircuitProbeUptimeMs: Long = 0L
    private var circuitRecoveryProbeInFlight: Boolean = false
    private var circuitRecoveryProbeToken: Long = 0L

    private class OpFailureBudget {
        var consecutiveFailures: Int = 0
        var windowStartUptimeMs: Long = 0L
        var hasWindowStart: Boolean = false
        var isBackoffOpen: Boolean = false
        var backoffUntilUptimeMs: Long = 0L
        var halfOpenProbeInFlight: Boolean = false
        var halfOpenProbeToken: Long = 0L
        var halfOpenProbeStartedUptimeMs: Long = 0L
        var lastReason: String? = null

        fun reset() {
            consecutiveFailures = 0
            windowStartUptimeMs = 0L
            hasWindowStart = false
            isBackoffOpen = false
            backoffUntilUptimeMs = 0L
            halfOpenProbeInFlight = false
            halfOpenProbeStartedUptimeMs = 0L
            lastReason = null
            // Keep halfOpenProbeToken monotonic across resets so stale probes can never collide.
        }
    }

    private val opBudgets: Array<OpFailureBudget> = Array(PrivilegedOpClass.entries.size) {
        OpFailureBudget()
    }

    @Volatile
    private var lastObservedWriteSecureSettingsGranted: Boolean = false

    @Volatile
    private var hasHomeTrackerConfigured: Boolean = false

    @Volatile
    private var hasRecordedHomeVisit: Boolean = false

    @Volatile
    private var lastHomeVisitedUptimeMs: Long = 0L

    @Volatile
    private var isCurrentlyAtHome: Boolean = false

    @Volatile
    private var publishedCapabilityState: PrivilegedCapabilityState = PrivilegedCapabilityState.StandardOnly

    @Volatile
    private var publishedDiagnostics: ShizukuDiagnosticsSnapshot = ShizukuDiagnosticsSnapshot()

    @Volatile
    private var lastObservedSystemBackState: SystemBackGestureState = SystemBackGestureState()

    @Volatile
    private var managedSystemBackSuppressionActive: Boolean = false

    @Volatile
    private var cachedRunningTasksSnapshot: RunningTasksSnapshot = RunningTasksSnapshot()

    @Volatile
    private var runningTasksCacheValid: Boolean = false

    @Volatile
    private var isOptInEnabled: Boolean = false

    @Volatile
    private var isHydratedFlag: Boolean = false

    @Volatile
    private var isPersistenceDegradedFlag: Boolean = false

    @Volatile
    private var isCircuitOpen: Boolean = false

    @Volatile
    private var circuitTripReason: String? = null

    @Volatile
    private var circuitTripCount: Int = 0

    @Volatile
    private var activeBackend: ShizukuBackendKind = ShizukuBackendKind.NONE

    @Volatile
    private var removeTaskSupportedFlag: Boolean = true

    @Volatile
    private var lastObservedInstalled: Boolean = false

    @Volatile
    private var lastObservedBinderAlive: Boolean = false

    @Volatile
    private var lastObservedPermStatus: ShizukuPermissionStatus = ShizukuPermissionStatus.NOT_INSTALLED

    init {
        require(circuitRecoveryCooldownMs >= 0L) {
            "circuitRecoveryCooldownMs ($circuitRecoveryCooldownMs) must be >= 0"
        }
        require(opFailureThreshold >= 1) {
            "opFailureThreshold ($opFailureThreshold) must be >= 1"
        }
        require(opFailureWindowMs > 0L) {
            "opFailureWindowMs ($opFailureWindowMs) must be > 0"
        }
        require(opBackoffCooldownMs >= 0L) {
            "opBackoffCooldownMs ($opBackoffCooldownMs) must be >= 0"
        }
        synchronized(stateLock) {
            publishSnapshotLocked()
        }
    }

    override val capabilityState: PrivilegedCapabilityState
        get() = publishedCapabilityState

    override val isForceCloseSupported: Boolean
        get() = publishedCapabilityState is PrivilegedCapabilityState.ShizukuReady

    override val isWriteSecureSettingsGranted: Boolean
        get() = lastObservedWriteSecureSettingsGranted

    override val isSystemBackControlAvailable: Boolean
        get() = lastObservedWriteSecureSettingsGranted ||
            publishedCapabilityState is PrivilegedCapabilityState.ShizukuReady

    val diagnosticsSnapshot: ShizukuDiagnosticsSnapshot
        get() = publishedDiagnostics

    fun peekCachedRunningTasksSnapshot(): RunningTasksSnapshot = cachedRunningTasksSnapshot

    fun shouldAutoRestoreSystemBack(): Boolean =
        managedSystemBackSuppressionActive || lastObservedSystemBackState.hasAnyEdgeDisabled

    fun isRunningTasksCacheExpired(): Boolean {
        if (publishedCapabilityState !is PrivilegedCapabilityState.ShizukuReady) return true
        val cached = cachedRunningTasksSnapshot
        if (!runningTasksCacheValid) return true
        val elapsed = clock.nowUptimeMs() - cached.capturedAtUptimeMs
        return elapsed < 0L || elapsed >= runningTasksTtlMs
    }

    fun updatePersistenceHealth(
        isHydrated: Boolean,
        isPersistenceDegraded: Boolean,
    ) {
        synchronized(stateLock) {
            isHydratedFlag = isHydrated
            isPersistenceDegradedFlag = isPersistenceDegraded
            publishSnapshotLocked()
        }
    }

    fun setOptInEnabled(enabled: Boolean): PrivilegedCapabilityState {
        if (!enabled) {
            val wsGranted = probeWriteSecureSettingsGranted()
            var shellForRestore: ShizukuShellPort? = null
            synchronized(stateLock) {
                lastObservedWriteSecureSettingsGranted = wsGranted
                if (!wsGranted &&
                    publishedCapabilityState is PrivilegedCapabilityState.ShizukuReady &&
                    (managedSystemBackSuppressionActive ||
                        lastObservedSystemBackState.hasAnyEdgeDisabled ||
                        inFlightSuppressionWrites > 0)
                ) {
                    shellForRestore = shellPort
                }
                stateEpoch++
                isOptInEnabled = false
                isCircuitOpen = false
                circuitTripReason = null
                circuitAutoRecoveryEligible = true
                hasCircuitProbeTimestamp = false
                circuitRecoveryProbeInFlight = false
                circuitRecoveryProbeToken++
                resetAllOpBudgetsLocked()
                activeBackend = ShizukuBackendKind.NONE
                clearRunningTasksCacheLocked()
                if (!wsGranted) {
                    managedSystemBackSuppressionActive = false
                    lastObservedSystemBackState = SystemBackGestureState()
                    systemBackStateSeq++
                }
                lastObservedInstalled = false
                lastObservedBinderAlive = false
                lastObservedPermStatus = ShizukuPermissionStatus.NOT_INSTALLED
                publishedCapabilityState = PrivilegedCapabilityState.StandardOnly
                publishSnapshotLocked()
            }
            val restoreShell = shellForRestore
            if (restoreShell != null) {
                synchronized(systemBackMutationLock) {
                    val keys = arrayOf(
                        SETTING_BACK_GESTURE_INSET_LEFT,
                        SETTING_BACK_GESTURE_INSET_RIGHT,
                    )
                    for (key in keys) {
                        try {
                            restoreShell.executeCommand(
                                listOf("settings", "delete", "secure", key),
                                shellTimeoutMs,
                            )
                        } catch (t: Throwable) {
                            val chain = causalChain(t)
                            rethrowVmErrors(chain)
                            onErrorLogger("Shizuku 4D best-effort restore failed on opt-out for $key", t)
                        }
                    }
                }
            }
            return PrivilegedCapabilityState.StandardOnly
        }
        synchronized(stateLock) {
            isOptInEnabled = true
        }
        return refreshStatus()
    }

    fun refreshStatus(): PrivilegedCapabilityState {
        val preSyncSeq = synchronized(stateLock) { systemBackStateSeq }
        val wssSync = syncSecureSettingsOutsideLock()

        val startEpoch: Long
        val wasCircuitOpen: Boolean
        var myProbeToken = 0L
        synchronized(stateLock) {
            applySecureSettingsSyncLocked(wssSync, preSyncSeq)
            if (!isOptInEnabled) {
                activeBackend = ShizukuBackendKind.NONE
                clearRunningTasksCacheLocked()
                if (!wssSync.granted && wssSync.readErrorState == null) {
                    lastObservedSystemBackState = SystemBackGestureState()
                    systemBackStateSeq++
                }
                publishedCapabilityState = PrivilegedCapabilityState.StandardOnly
                publishSnapshotLocked()
                return PrivilegedCapabilityState.StandardOnly
            }
            if (isCircuitOpen) {
                val now = clock.nowUptimeMs().coerceAtLeast(0L)
                val elapsed = now - lastCircuitProbeUptimeMs
                val inCooldown = hasCircuitProbeTimestamp && elapsed in 0L until circuitRecoveryCooldownMs
                if (!circuitAutoRecoveryEligible || circuitRecoveryProbeInFlight || inCooldown) {
                    val degraded = PrivilegedCapabilityState.Degraded(circuitTripReason ?: "circuit_breaker_open")
                    activeBackend = ShizukuBackendKind.NONE
                    clearRunningTasksCacheLocked()
                    if (!wssSync.granted && wssSync.readErrorState == null) {
                        lastObservedSystemBackState = SystemBackGestureState()
                        systemBackStateSeq++
                    }
                    publishedCapabilityState = degraded
                    publishSnapshotLocked()
                    return degraded
                }
                lastCircuitProbeUptimeMs = now
                hasCircuitProbeTimestamp = true
                circuitRecoveryProbeInFlight = true
                myProbeToken = ++circuitRecoveryProbeToken
                wasCircuitOpen = true
                startEpoch = stateEpoch
                publishSnapshotLocked()
            } else {
                wasCircuitOpen = false
                startEpoch = stateEpoch
            }
        }

        val probed = try {
            val installed = gateway.isShizukuInstalled()
            if (!installed) {
                ProbeOutcome(
                    installed = false,
                    binderAlive = false,
                    permStatus = ShizukuPermissionStatus.NOT_INSTALLED,
                    capability = PrivilegedCapabilityState.StandardOnly,
                )
            } else {
                val alive = gateway.pingBinder()
                if (!alive) {
                    ProbeOutcome(
                        installed = true,
                        binderAlive = false,
                        permStatus = ShizukuPermissionStatus.BINDER_NOT_RUNNING,
                        capability = PrivilegedCapabilityState.StandardOnly,
                    )
                } else {
                    val granted = gateway.isPermissionGranted()
                    if (!granted) {
                        ProbeOutcome(
                            installed = true,
                            binderAlive = true,
                            permStatus = ShizukuPermissionStatus.PERMISSION_REQUIRED,
                            capability = PrivilegedCapabilityState.StandardOnly,
                        )
                    } else {
                        ProbeOutcome(
                            installed = true,
                            binderAlive = true,
                            permStatus = ShizukuPermissionStatus.GRANTED,
                            capability = PrivilegedCapabilityState.ShizukuReady,
                        )
                    }
                }
            }
        } catch (t: Throwable) {
            val chain = causalChain(t)
            rethrowVmErrors(chain)
            val reason = reasonFromChain(chain)
            val linkageFailure = hasLinkageFailure(chain)
            if (!wasCircuitOpen) {
                return tripCircuitBreaker(
                    reason = reason,
                    cause = t,
                    autoRecoveryEligible = !linkageFailure,
                )
            }
            onErrorLogger("Shizuku circuit breaker auto-recovery probe failed: $reason", t)
            synchronized(stateLock) {
                if (!isOptInEnabled || stateEpoch != startEpoch) {
                    return publishedCapabilityState
                }
                lastCircuitProbeUptimeMs = clock.nowUptimeMs().coerceAtLeast(0L)
                hasCircuitProbeTimestamp = true
                circuitTripReason = reason
                if (linkageFailure) {
                    circuitAutoRecoveryEligible = false
                }
                val degraded = PrivilegedCapabilityState.Degraded(reason)
                publishedCapabilityState = degraded
                publishSnapshotLocked()
                return degraded
            }
        } finally {
            if (wasCircuitOpen) {
                synchronized(stateLock) {
                    if (circuitRecoveryProbeToken == myProbeToken) {
                        circuitRecoveryProbeInFlight = false
                    }
                }
            }
        }

        synchronized(stateLock) {
            if (!isOptInEnabled || stateEpoch != startEpoch) {
                return publishedCapabilityState
            }
            if (!wasCircuitOpen && isCircuitOpen) {
                return publishedCapabilityState
            }
            lastObservedInstalled = probed.installed
            lastObservedBinderAlive = probed.binderAlive
            lastObservedPermStatus = probed.permStatus
            if (probed.capability is PrivilegedCapabilityState.ShizukuReady) {
                if (wasCircuitOpen) {
                    isCircuitOpen = false
                    circuitTripReason = null
                    circuitAutoRecoveryEligible = true
                    hasCircuitProbeTimestamp = false
                    resetAllOpBudgetsLocked()
                }
                if (activeBackend == ShizukuBackendKind.NONE) {
                    activeBackend = ShizukuBackendKind.BINDER
                }
                publishedCapabilityState = probed.capability
                publishSnapshotLocked()
                return probed.capability
            }
            if (wasCircuitOpen) {
                lastCircuitProbeUptimeMs = clock.nowUptimeMs().coerceAtLeast(0L)
                hasCircuitProbeTimestamp = true
                publishSnapshotLocked()
                return publishedCapabilityState
            }
            activeBackend = ShizukuBackendKind.NONE
            clearRunningTasksCacheLocked()
            if (!lastObservedWriteSecureSettingsGranted) {
                lastObservedSystemBackState = SystemBackGestureState()
                systemBackStateSeq++
            }
            publishedCapabilityState = probed.capability
            publishSnapshotLocked()
            return probed.capability
        }
    }

    fun onBinderReceived(): PrivilegedCapabilityState {
        synchronized(stateLock) {
            if (!isOptInEnabled) return publishedCapabilityState
            isCircuitOpen = false
            circuitTripReason = null
            circuitAutoRecoveryEligible = true
            hasCircuitProbeTimestamp = false
            circuitRecoveryProbeInFlight = false
            circuitRecoveryProbeToken++
            resetAllOpBudgetsLocked()
            stateEpoch++
        }
        return refreshStatus()
    }

    fun onBinderDead() {
        synchronized(stateLock) {
            stateEpoch++
            lastObservedBinderAlive = false
            if (lastObservedInstalled) {
                lastObservedPermStatus = ShizukuPermissionStatus.BINDER_NOT_RUNNING
            }
            activeBackend = ShizukuBackendKind.NONE
            clearRunningTasksCacheLocked()
            resetAllOpBudgetsLocked()
            circuitRecoveryProbeInFlight = false
            circuitRecoveryProbeToken++
            if (!lastObservedWriteSecureSettingsGranted) {
                lastObservedSystemBackState = SystemBackGestureState()
                systemBackStateSeq++
            }
            if (isOptInEnabled) {
                isCircuitOpen = true
                circuitTripReason = "binder_dead"
                circuitAutoRecoveryEligible = true
                lastCircuitProbeUptimeMs = clock.nowUptimeMs().coerceAtLeast(0L)
                hasCircuitProbeTimestamp = true
                circuitTripCount++
                publishedCapabilityState = PrivilegedCapabilityState.Degraded("binder_dead")
            } else {
                publishedCapabilityState = PrivilegedCapabilityState.StandardOnly
            }
            publishSnapshotLocked()
        }
    }

    fun onPermissionResult(granted: Boolean): PrivilegedCapabilityState {
        synchronized(stateLock) {
            if (!isOptInEnabled) return publishedCapabilityState
            stateEpoch++
            if (!granted) {
                activeBackend = ShizukuBackendKind.NONE
                clearRunningTasksCacheLocked()
                if (!lastObservedWriteSecureSettingsGranted) {
                    lastObservedSystemBackState = SystemBackGestureState()
                    systemBackStateSeq++
                }
                lastObservedPermStatus = if (lastObservedInstalled && lastObservedBinderAlive) {
                    ShizukuPermissionStatus.PERMISSION_REQUIRED
                } else {
                    lastObservedPermStatus
                }
                if (!isCircuitOpen) {
                    publishedCapabilityState = PrivilegedCapabilityState.StandardOnly
                }
                publishSnapshotLocked()
                return publishedCapabilityState
            }
            isCircuitOpen = false
            circuitTripReason = null
            circuitAutoRecoveryEligible = true
            hasCircuitProbeTimestamp = false
            circuitRecoveryProbeInFlight = false
            circuitRecoveryProbeToken++
            resetAllOpBudgetsLocked()
        }
        return refreshStatus()
    }

    fun requestShizukuPermission(requestCode: Int = DEFAULT_PERMISSION_REQUEST_CODE): Boolean {
        synchronized(stateLock) {
            if (!isOptInEnabled) return false
        }
        return try {
            if (!gateway.isShizukuInstalled() || !gateway.pingBinder()) {
                refreshStatus()
                return false
            }
            if (gateway.isPermissionGranted()) {
                synchronized(stateLock) {
                    if (!isOptInEnabled) return false
                    isCircuitOpen = false
                    circuitTripReason = null
                    circuitAutoRecoveryEligible = true
                    hasCircuitProbeTimestamp = false
                    circuitRecoveryProbeInFlight = false
                    circuitRecoveryProbeToken++
                    resetAllOpBudgetsLocked()
                    stateEpoch++
                }
                refreshStatus()
                return true
            }
            synchronized(stateLock) {
                if (!isOptInEnabled) return false
                hasCircuitProbeTimestamp = false
                circuitRecoveryProbeInFlight = false
                circuitRecoveryProbeToken++
            }
            gateway.requestPermission(requestCode)
        } catch (t: Throwable) {
            val chain = causalChain(t)
            rethrowVmErrors(chain)
            tripCircuitBreaker(
                reason = reasonFromChain(chain),
                cause = t,
                autoRecoveryEligible = !hasLinkageFailure(chain),
            )
            false
        }
    }

    fun resetCircuitBreakerAndProbe(): PrivilegedCapabilityState {
        synchronized(stateLock) {
            stateEpoch++
            isCircuitOpen = false
            circuitTripReason = null
            circuitAutoRecoveryEligible = true
            hasCircuitProbeTimestamp = false
            circuitRecoveryProbeInFlight = false
            circuitRecoveryProbeToken++
            resetAllOpBudgetsLocked()
            removeTaskSupportedFlag = true
        }
        return refreshStatus()
    }

    override fun notifyForegroundIsHome(isHome: Boolean, uptimeMs: Long) {
        val safeUptime = uptimeMs.coerceAtLeast(0L)
        synchronized(homeTrackerLock) {
            hasHomeTrackerConfigured = true
            val wasAtHome = isCurrentlyAtHome
            isCurrentlyAtHome = isHome
            if (isHome || wasAtHome) {
                lastHomeVisitedUptimeMs = safeUptime
                hasRecordedHomeVisit = true
            }
        }
    }

    override fun notifyGlobalHomeDispatched(uptimeMs: Long) {
        val safeUptime = uptimeMs.coerceAtLeast(0L)
        synchronized(homeTrackerLock) {
            hasHomeTrackerConfigured = true
            isCurrentlyAtHome = true
            lastHomeVisitedUptimeMs = safeUptime
            hasRecordedHomeVisit = true
        }
    }

    internal fun effectivePostHomeBypassNeeded(): Boolean {
        isPostHomeBypassNeeded?.let { return it() }
        val configured: Boolean
        val atHome: Boolean
        val recordedVisit: Boolean
        val visitedAt: Long
        synchronized(homeTrackerLock) {
            configured = hasHomeTrackerConfigured
            atHome = isCurrentlyAtHome
            recordedVisit = hasRecordedHomeVisit
            visitedAt = lastHomeVisitedUptimeMs
        }
        if (!configured) return true
        if (atHome) return true
        if (!recordedVisit) return false
        val now = clock.nowUptimeMs()
        return now >= visitedAt && (now - visitedAt) <= POST_HOME_BYPASS_WINDOW_MS
    }

    override fun tryLaunchAppPairPrivileged(
        primaryPackageName: String,
        primaryActivityName: String?,
        primaryUserId: Int,
        secondaryPackageName: String,
        secondaryActivityName: String?,
        secondaryUserId: Int,
        transitionMode: AppLaunchTransitionMode,
    ): AppPairPrivilegedLaunchResult? {
        val primaryPkg = primaryPackageName.trim()
        val secondaryPkg = secondaryPackageName.trim()
        val readyEpoch = captureReadySplitEpochOrNull() ?: return null
        if (primaryPkg.isEmpty() ||
            secondaryPkg.isEmpty() ||
            primaryUserId < 0 ||
            secondaryUserId < 0 ||
            !PackageTokenValidator.isValidPackageName(primaryPkg) ||
            !PackageTokenValidator.isValidPackageName(secondaryPkg)
        ) {
            return AppPairPrivilegedLaunchResult(
                primaryResult = LaunchAppResult.FailedSafe(primaryPkg.ifEmpty { primaryPackageName }, "invalid_split_args"),
                secondaryResult = LaunchAppResult.FailedSafe(secondaryPkg.ifEmpty { secondaryPackageName }, "invalid_split_args"),
                splitConfirmed = false,
            )
        }

        when (val priCheck = resolveSplitComponentSafe(primaryPkg, primaryUserId, primaryActivityName)) {
            SplitComponentResolution.NotFound -> {
                return AppPairPrivilegedLaunchResult(
                    primaryResult = LaunchAppResult.NotFound(primaryPkg),
                    secondaryResult = LaunchAppResult.FailedSafe(secondaryPkg, "aborted_primary_not_found"),
                    splitConfirmed = false,
                )
            }
            is SplitComponentResolution.Failed -> {
                return AppPairPrivilegedLaunchResult(
                    primaryResult = LaunchAppResult.FailedSafe(primaryPkg, priCheck.reason),
                    secondaryResult = LaunchAppResult.FailedSafe(secondaryPkg, "aborted_primary_failed"),
                    splitConfirmed = false,
                )
            }
            SplitComponentResolution.Available -> Unit
        }

        when (val secCheck = resolveSplitComponentSafe(secondaryPkg, secondaryUserId, secondaryActivityName)) {
            SplitComponentResolution.NotFound -> {
                val priLaunch = launchApp(primaryPkg, transitionMode, primaryUserId, primaryActivityName)
                return AppPairPrivilegedLaunchResult(
                    primaryResult = priLaunch,
                    secondaryResult = LaunchAppResult.NotFound(secondaryPkg),
                    splitConfirmed = false,
                )
            }
            is SplitComponentResolution.Failed -> {
                val priLaunch = launchApp(primaryPkg, transitionMode, primaryUserId, primaryActivityName)
                return AppPairPrivilegedLaunchResult(
                    primaryResult = priLaunch,
                    secondaryResult = LaunchAppResult.FailedSafe(secondaryPkg, secCheck.reason),
                    splitConfirmed = false,
                )
            }
            SplitComponentResolution.Available -> Unit
        }

        val primaryKey = AppProfileKey(primaryPkg, primaryUserId)
        val secondaryKey = AppProfileKey(secondaryPkg, secondaryUserId)
        invalidateRunningTasksCache()
        val initialSnap = queryRunningTasksSnapshot()
        var secondaryTaskId = initialSnap.taskIdsByApp[secondaryKey]?.takeIf { it >= 0 }

        if (secondaryTaskId == null) {
            val secLaunch = launchApp(
                packageName = secondaryPkg,
                transitionMode = AppLaunchTransitionMode.INSTANT_NONE,
                userId = secondaryUserId,
                activityName = secondaryActivityName,
            )
            if (secLaunch !is LaunchAppResult.Launched) {
                val priLaunch = launchApp(primaryPkg, transitionMode, primaryUserId, primaryActivityName)
                return AppPairPrivilegedLaunchResult(
                    primaryResult = priLaunch,
                    secondaryResult = secLaunch,
                    splitConfirmed = false,
                )
            }
            secondaryTaskId = pollForTaskId(
                key = secondaryKey,
                expectedEpoch = readyEpoch,
            )?.second
        }

        val priLaunch = launchApp(
            packageName = primaryPkg,
            transitionMode = transitionMode,
            userId = primaryUserId,
            activityName = primaryActivityName,
        )
        if (priLaunch !is LaunchAppResult.Launched) {
            return AppPairPrivilegedLaunchResult(
                primaryResult = priLaunch,
                secondaryResult = LaunchAppResult.Launched(usedPrivilegedBypass = true),
                splitConfirmed = false,
            )
        }

        val resolvedPairTasks = pollUntilDistinctPairTasks(
            primaryKey = primaryKey,
            secondaryKey = secondaryKey,
            initialSecondaryTaskId = secondaryTaskId,
            expectedEpoch = readyEpoch,
        )
        if (resolvedPairTasks == null) {
            invalidateRunningTasksCache()
            return AppPairPrivilegedLaunchResult(
                primaryResult = priLaunch,
                secondaryResult = LaunchAppResult.Launched(usedPrivilegedBypass = true),
                splitConfirmed = false,
            )
        }

        val moveConfirmed = executeWmShellMoveToSideStage(resolvedPairTasks.second)
        invalidateRunningTasksCache()
        return AppPairPrivilegedLaunchResult(
            primaryResult = priLaunch,
            secondaryResult = LaunchAppResult.Launched(usedPrivilegedBypass = true),
            splitConfirmed = moveConfirmed,
        )
    }

    override fun tryLaunchSingleAppSplitScreenPrivileged(
        targetPackageName: String,
        targetActivityName: String?,
        targetUserId: Int,
        originPackageName: String?,
        originUserId: Int,
        transitionMode: AppLaunchTransitionMode,
    ): SingleAppPrivilegedSplitResult? {
        val targetPkg = targetPackageName.trim()
        val readyEpoch = captureReadySplitEpochOrNull() ?: return null
        if (targetPkg.isEmpty() ||
            targetUserId < 0 ||
            !PackageTokenValidator.isValidPackageName(targetPkg)
        ) {
            return SingleAppPrivilegedSplitResult(
                targetResult = LaunchAppResult.FailedSafe(targetPkg.ifEmpty { targetPackageName }, "invalid_split_args"),
                splitConfirmed = false,
            )
        }

        when (val check = resolveSplitComponentSafe(targetPkg, targetUserId, targetActivityName)) {
            SplitComponentResolution.NotFound -> {
                return SingleAppPrivilegedSplitResult(
                    targetResult = LaunchAppResult.NotFound(targetPkg),
                    splitConfirmed = false,
                )
            }
            is SplitComponentResolution.Failed -> {
                return SingleAppPrivilegedSplitResult(
                    targetResult = LaunchAppResult.FailedSafe(targetPkg, check.reason),
                    splitConfirmed = false,
                )
            }
            SplitComponentResolution.Available -> Unit
        }

        val targetKey = AppProfileKey(targetPkg, targetUserId)
        invalidateRunningTasksCache()
        val initialSnap = queryRunningTasksSnapshot()
        val homes = homePackagesProvider()
        val explicitOrigin = originPackageName
            ?.trim()
            ?.takeIf {
                it.isNotEmpty() &&
                    originUserId >= 0 &&
                    PackageTokenValidator.isValidPackageName(it) &&
                    it != ownPackageName &&
                    it !in homes
            }
            ?.let { AppProfileKey(it, originUserId) }
        val inferredOrigin = initialSnap.topTaskApp?.takeIf {
            initialSnap.isTopTaskVisible &&
                it.packageName != ownPackageName &&
                it.packageName !in homes
        }
        val originKey = (explicitOrigin ?: inferredOrigin)?.takeIf { it != targetKey }

        var targetTaskId = initialSnap.taskIdsByApp[targetKey]?.takeIf { it >= 0 }
        if (targetTaskId == null) {
            val targetLaunch = launchApp(
                packageName = targetPkg,
                transitionMode = AppLaunchTransitionMode.INSTANT_NONE,
                userId = targetUserId,
                activityName = targetActivityName,
            )
            if (targetLaunch !is LaunchAppResult.Launched) {
                return SingleAppPrivilegedSplitResult(
                    targetResult = targetLaunch,
                    splitConfirmed = false,
                )
            }
            targetTaskId = pollForTaskId(
                key = targetKey,
                expectedEpoch = readyEpoch,
            )?.second

            if (originKey != null) {
                val originLaunch = launchApp(
                    packageName = originKey.packageName,
                    transitionMode = AppLaunchTransitionMode.INSTANT_NONE,
                    userId = originKey.userId,
                    activityName = null,
                )
                if (originLaunch is LaunchAppResult.Launched) {
                    val settled = pollUntilOriginRestoredToTop(
                        originKey = originKey,
                        targetKey = targetKey,
                        knownTargetTaskId = targetTaskId,
                        expectedEpoch = readyEpoch,
                    )
                    if (settled != null) {
                        targetTaskId = settled
                    }
                }
            }
        }

        if (targetTaskId == null || targetTaskId < 0) {
            invalidateRunningTasksCache()
            return SingleAppPrivilegedSplitResult(
                targetResult = LaunchAppResult.Launched(usedPrivilegedBypass = true),
                splitConfirmed = false,
            )
        }

        val moveConfirmed = executeWmShellMoveToSideStage(targetTaskId)
        invalidateRunningTasksCache()
        return SingleAppPrivilegedSplitResult(
            targetResult = LaunchAppResult.Launched(usedPrivilegedBypass = true),
            splitConfirmed = moveConfirmed,
        )
    }

    private sealed interface SplitComponentResolution {
        data object Available : SplitComponentResolution
        data object NotFound : SplitComponentResolution
        data class Failed(val reason: String) : SplitComponentResolution
    }

    private fun captureReadySplitEpochOrNull(): Long? = synchronized(stateLock) {
        if (publishedCapabilityState is PrivilegedCapabilityState.ShizukuReady &&
            isOptInEnabled &&
            !isCircuitOpen &&
            shellPort != null
        ) {
            stateEpoch
        } else {
            null
        }
    }

    private fun isSplitEpochStillValid(expectedEpoch: Long): Boolean = synchronized(stateLock) {
        publishedCapabilityState is PrivilegedCapabilityState.ShizukuReady &&
            isOptInEnabled &&
            !isCircuitOpen &&
            stateEpoch == expectedEpoch &&
            shellPort != null
    }

    private fun resolveSplitComponentSafe(
        packageName: String,
        userId: Int,
        activityName: String?,
    ): SplitComponentResolution {
        val resolved = try {
            gateway.resolveLaunchComponent(packageName, userId, activityName)
        } catch (t: Throwable) {
            val chain = causalChain(t)
            rethrowVmErrors(chain)
            return if (isCrossProfileRestrictedFailure(userId, chain)) {
                onErrorLogger("Cross-profile component resolution restricted for $packageName@u$userId", t)
                SplitComponentResolution.Failed(CROSS_PROFILE_RESTRICTED_REASON)
            } else {
                val reason = reasonFromChain(chain)
                if (hasDeadBinderFailure(chain) || !isGatewayHealthy()) {
                    tripCircuitBreaker(reason, t, autoRecoveryEligible = !hasLinkageFailure(chain))
                } else {
                    onErrorLogger("Split component resolution failed non-fatally for $packageName@u$userId", t)
                }
                SplitComponentResolution.Failed(reason)
            }
        } ?: return SplitComponentResolution.NotFound
        if (!PackageTokenValidator.isValidPackageName(resolved.packageName) ||
            !PackageTokenValidator.isValidClassName(resolved.activityClassName) ||
            resolved.userId < 0
        ) {
            return SplitComponentResolution.Failed("invalid_component_token")
        }
        return SplitComponentResolution.Available
    }

    private fun pollForTaskId(
        key: AppProfileKey,
        expectedEpoch: Long,
    ): Pair<RunningTasksSnapshot, Int>? {
        val startedMs = clock.nowUptimeMs()
        for (step in 0..SPLIT_TASK_POLL_MAX_STEPS) {
            if (!isSplitEpochStillValid(expectedEpoch) || Thread.currentThread().isInterrupted) {
                return null
            }
            invalidateRunningTasksCache()
            val snap = queryRunningTasksSnapshot()
            val tid = snap.taskIdsByApp[key]?.takeIf { it >= 0 }
            if (tid != null) {
                return snap to tid
            }
            val elapsedMs = clock.nowUptimeMs() - startedMs
            if (step == SPLIT_TASK_POLL_MAX_STEPS || elapsedMs >= SPLIT_TASK_POLL_TIMEOUT_MS) {
                break
            }
            try {
                sleeper.sleepMs(SPLIT_TASK_POLL_INTERVAL_MS)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                return null
            }
        }
        return null
    }

    private fun pollUntilDistinctPairTasks(
        primaryKey: AppProfileKey,
        secondaryKey: AppProfileKey,
        initialSecondaryTaskId: Int?,
        expectedEpoch: Long,
    ): Pair<Int, Int>? {
        val startedMs = clock.nowUptimeMs()
        var latestSecondaryTaskId = initialSecondaryTaskId?.takeIf { it >= 0 }
        for (step in 0..SPLIT_TASK_POLL_MAX_STEPS) {
            if (!isSplitEpochStillValid(expectedEpoch) || Thread.currentThread().isInterrupted) {
                return null
            }
            invalidateRunningTasksCache()
            val snap = queryRunningTasksSnapshot()
            snap.taskIdsByApp[secondaryKey]?.takeIf { it >= 0 }?.let { freshSec ->
                latestSecondaryTaskId = freshSec
            }
            val priId = snap.taskIdsByApp[primaryKey]?.takeIf { it >= 0 }
            val secId = latestSecondaryTaskId
            if (priId != null && secId != null && priId != secId) {
                return priId to secId
            }
            val elapsedMs = clock.nowUptimeMs() - startedMs
            if (step == SPLIT_TASK_POLL_MAX_STEPS || elapsedMs >= SPLIT_TASK_POLL_TIMEOUT_MS) {
                break
            }
            try {
                sleeper.sleepMs(SPLIT_TASK_POLL_INTERVAL_MS)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                return null
            }
        }
        return null
    }

    private fun pollUntilOriginRestoredToTop(
        originKey: AppProfileKey,
        targetKey: AppProfileKey,
        knownTargetTaskId: Int?,
        expectedEpoch: Long,
    ): Int? {
        val startedMs = clock.nowUptimeMs()
        var latestTargetTaskId = knownTargetTaskId?.takeIf { it >= 0 }
        for (step in 0..SPLIT_TASK_POLL_MAX_STEPS) {
            if (!isSplitEpochStillValid(expectedEpoch) || Thread.currentThread().isInterrupted) {
                return latestTargetTaskId
            }
            invalidateRunningTasksCache()
            val snap = queryRunningTasksSnapshot()
            snap.taskIdsByApp[targetKey]?.takeIf { it >= 0 }?.let { freshTarget ->
                latestTargetTaskId = freshTarget
            }
            val originTaskId = snap.taskIdsByApp[originKey]?.takeIf { it >= 0 }
            val tId = latestTargetTaskId
            if (originTaskId != null && tId != null && originTaskId != tId && snap.topTaskApp == originKey) {
                return tId
            }
            val elapsedMs = clock.nowUptimeMs() - startedMs
            if (step == SPLIT_TASK_POLL_MAX_STEPS || elapsedMs >= SPLIT_TASK_POLL_TIMEOUT_MS) {
                break
            }
            try {
                sleeper.sleepMs(SPLIT_TASK_POLL_INTERVAL_MS)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                return latestTargetTaskId
            }
        }
        return latestTargetTaskId
    }

    private fun executeWmShellMoveToSideStage(taskId: Int): Boolean {
        if (taskId < 0) return false
        val shell = synchronized(stateLock) {
            if (publishedCapabilityState is PrivilegedCapabilityState.ShizukuReady &&
                isOptInEnabled &&
                !isCircuitOpen
            ) {
                shellPort
            } else {
                null
            }
        } ?: return false

        val admission = tryAcquireOp(PrivilegedOpClass.SPLIT_STAGE)
        if (admission is OpAdmission.ShortCircuited) {
            return false
        }
        val halfOpenToken = (admission as OpAdmission.Allowed).halfOpenToken

        val argv = listOf(
            "/system/bin/dumpsys",
            "activity",
            "service",
            "SystemUIService",
            "WMShell",
            "splitscreen",
            "moveToSideStage",
            taskId.toString(),
            WMSHELL_MOVE_TO_SIDE_STAGE_POSITION_BOTTOM_RIGHT,
        )
        return try {
            val res = shell.executeCommand(argv, shellTimeoutMs)
            val failed = res.timedOut ||
                res.exitCode != 0 ||
                containsWmShellError(res.stdout, res.stderr)
            if (failed) {
                val reason = if (res.timedOut) {
                    "wmshell_timeout"
                } else {
                    "wmshell_exit_${res.exitCode}_timedOut_${res.timedOut}"
                }
                if (!isGatewayHealthy()) {
                    tripCircuitBreaker(reason, null)
                } else {
                    onErrorLogger(
                        "WMShell splitscreen moveToSideStage rejected for taskId=$taskId",
                        ShizukuRemoteExecutionException(reason),
                    )
                    recordOpFailure(PrivilegedOpClass.SPLIT_STAGE, reason, halfOpenToken)
                }
            } else {
                recordOpSuccess(PrivilegedOpClass.SPLIT_STAGE, halfOpenToken)
                updateActiveBackend(ShizukuBackendKind.SHELL_FALLBACK)
            }
            !failed
        } catch (t: Throwable) {
            val chain = causalChain(t)
            rethrowVmErrors(chain)
            val reason = reasonFromChain(chain)
            if (hasDeadBinderFailure(chain) || !isGatewayHealthy()) {
                tripCircuitBreaker(reason, t, autoRecoveryEligible = !hasLinkageFailure(chain))
            } else {
                onErrorLogger("WMShell splitscreen moveToSideStage threw for taskId=$taskId", t)
                recordOpFailure(PrivilegedOpClass.SPLIT_STAGE, reason, halfOpenToken)
            }
            false
        } finally {
            releaseHalfOpenProbeIfUnresolved(PrivilegedOpClass.SPLIT_STAGE, halfOpenToken)
        }
    }

    override fun launchApp(packageName: String): LaunchAppResult =
        launchInternal(
            packageName = packageName,
            adjacent = false,
            transitionMode = AppLaunchTransitionMode.SYSTEM_DEFAULT,
        )

    override fun launchApp(
        packageName: String,
        transitionMode: AppLaunchTransitionMode,
    ): LaunchAppResult = launchInternal(
        packageName = packageName,
        adjacent = false,
        transitionMode = transitionMode,
    )

    override fun launchApp(
        packageName: String,
        transitionMode: AppLaunchTransitionMode,
        userId: Int,
        activityName: String?,
    ): LaunchAppResult = launchInternal(
        packageName = packageName,
        adjacent = false,
        transitionMode = transitionMode,
        userId = userId,
        activityName = activityName,
    )

    override fun launchAppAdjacent(packageName: String): LaunchAppResult =
        launchInternal(
            packageName = packageName,
            adjacent = true,
            transitionMode = AppLaunchTransitionMode.SYSTEM_DEFAULT,
        )

    override fun launchAppAdjacent(
        packageName: String,
        transitionMode: AppLaunchTransitionMode,
    ): LaunchAppResult = launchInternal(
        packageName = packageName,
        adjacent = true,
        transitionMode = transitionMode,
    )

    override fun launchAppAdjacent(
        packageName: String,
        transitionMode: AppLaunchTransitionMode,
        userId: Int,
        activityName: String?,
    ): LaunchAppResult = launchInternal(
        packageName = packageName,
        adjacent = true,
        transitionMode = transitionMode,
        userId = userId,
        activityName = activityName,
    )

    private fun launchInternal(
        packageName: String,
        adjacent: Boolean,
        transitionMode: AppLaunchTransitionMode,
        userId: Int = AppProfileKey.PERSONAL_USER_ID,
        activityName: String? = null,
    ): LaunchAppResult {
        val trimmed = packageName.trim()
        if (trimmed.isEmpty()) {
            return LaunchAppResult.FailedSafe(packageName, "blank_package_name")
        }
        if (userId < 0) {
            return LaunchAppResult.FailedSafe(trimmed, "invalid_user_id")
        }
        if (publishedCapabilityState !is PrivilegedCapabilityState.ShizukuReady) {
            return delegateLaunchToStandard(trimmed, adjacent, transitionMode, userId, activityName)
        }
        if (!PackageTokenValidator.isValidPackageName(trimmed)) {
            return LaunchAppResult.FailedSafe(trimmed, "invalid_package_token")
        }

        val admission = tryAcquireOp(PrivilegedOpClass.LAUNCH)
        if (admission is OpAdmission.ShortCircuited) {
            return delegateLaunchToStandard(trimmed, adjacent, transitionMode, userId, activityName)
        }
        val halfOpenToken = (admission as OpAdmission.Allowed).halfOpenToken

        try {
            val target = try {
                gateway.resolveLaunchComponent(trimmed, userId, activityName)
            } catch (t: Throwable) {
                val chain = causalChain(t)
                rethrowVmErrors(chain)
                if (isCrossProfileRestrictedFailure(userId, chain)) {
                    onErrorLogger("Cross-profile component resolution restricted for ${trimmed}@u$userId", t)
                    recordOpNeutralChannelAlive(PrivilegedOpClass.LAUNCH, halfOpenToken)
                } else {
                    val reason = reasonFromChain(chain)
                    if (hasDeadBinderFailure(chain) || !isGatewayHealthy()) {
                        tripCircuitBreaker(reason, t, autoRecoveryEligible = !hasLinkageFailure(chain))
                    } else {
                        onErrorLogger("Shizuku 4A resolveLaunchComponent failed non-fatally for $trimmed", t)
                        recordOpFailure(PrivilegedOpClass.LAUNCH, reason, halfOpenToken)
                    }
                }
                return delegateLaunchToStandard(trimmed, adjacent, transitionMode, userId, activityName)
            } ?: return LaunchAppResult.NotFound(trimmed)

            if (!PackageTokenValidator.isValidPackageName(target.packageName) ||
                !PackageTokenValidator.isValidClassName(target.activityClassName) ||
                target.userId < 0
            ) {
                return LaunchAppResult.FailedSafe(trimmed, "invalid_component_token")
            }

            val binderOutcome = try {
                val startStatus = binderPort.startActivityPrivileged(target, adjacent, transitionMode)
                if (startStatus >= 0) {
                    recordOpSuccess(PrivilegedOpClass.LAUNCH, halfOpenToken)
                    updateActiveBackend(ShizukuBackendKind.BINDER)
                    return LaunchAppResult.Launched(usedPrivilegedBypass = true)
                }
                ShizukuRemoteExecutionException("startActivityPrivileged returned $startStatus")
            } catch (t: Throwable) {
                t
            }

            val binderChain = causalChain(binderOutcome)
            rethrowVmErrors(binderChain)
            if (isCrossProfileRestrictedFailure(target.userId, binderChain)) {
                onErrorLogger(
                    "Cross-profile Binder startActivity restricted for ${target.packageName}@u${target.userId}; falling back to standard",
                    binderOutcome,
                )
                recordOpNeutralChannelAlive(PrivilegedOpClass.LAUNCH, halfOpenToken)
                return delegateLaunchToStandard(trimmed, adjacent, transitionMode, target.userId, activityName)
            }
            if (hasDeadBinderFailure(binderChain)) {
                tripCircuitBreaker(reasonFromChain(binderChain), binderOutcome)
                return delegateLaunchToStandard(trimmed, adjacent, transitionMode, target.userId, activityName)
            }
            if (!isBinderFallbackEligible(binderChain)) {
                val reason = reasonFromChain(binderChain)
                if (!isGatewayHealthy()) {
                    tripCircuitBreaker(reason, binderOutcome, autoRecoveryEligible = !hasLinkageFailure(binderChain))
                } else {
                    onErrorLogger("Shizuku 4A Binder launch failed non-fatally: $reason", binderOutcome)
                    recordOpFailure(PrivilegedOpClass.LAUNCH, reason, halfOpenToken)
                }
                return delegateLaunchToStandard(trimmed, adjacent, transitionMode, target.userId, activityName)
            }

            val shell = shellPort
            if (shell == null) {
                tripCircuitBreaker(reasonFromChain(binderChain), binderOutcome, autoRecoveryEligible = false)
                return delegateLaunchToStandard(trimmed, adjacent, transitionMode, target.userId, activityName)
            }

            val baseFlags = if (adjacent) ADJACENT_LAUNCH_FLAGS else LAUNCH_FLAGS
            val effectiveFlags = if (transitionMode == AppLaunchTransitionMode.INSTANT_NONE) {
                baseFlags or NO_ANIMATION_FLAG
            } else {
                baseFlags
            }
            val argv = listOf(
                "cmd",
                "activity",
                "start-activity",
                "--user",
                target.userId.toString(),
                "-a",
                "android.intent.action.MAIN",
                "-c",
                "android.intent.category.LAUNCHER",
                "-f",
                effectiveFlags.toString(),
                "-n",
                "${target.packageName}/${target.activityClassName}",
            )
            return try {
                val res = shell.executeCommand(argv, shellTimeoutMs)
                val hasCrossProfileDenial = !res.timedOut &&
                    isCrossProfileRestrictedFailure(target.userId, emptyList(), res)
                if (hasCrossProfileDenial) {
                    onErrorLogger(
                        "Cross-profile shell startActivity denied for ${target.packageName}@u${target.userId}; falling back to standard",
                        ShizukuRemoteExecutionException(
                            res.stderr.ifBlank { res.stdout }.ifBlank { CROSS_PROFILE_RESTRICTED_REASON }.take(200),
                        ),
                    )
                    recordOpNeutralChannelAlive(PrivilegedOpClass.LAUNCH, halfOpenToken)
                    return delegateLaunchToStandard(trimmed, adjacent, transitionMode, target.userId, activityName)
                }
                val hasSecurityErr = res.stdout.contains("SecurityException", ignoreCase = true) ||
                    res.stderr.contains("SecurityException", ignoreCase = true)
                if (res.timedOut || res.exitCode != 0 || hasSecurityErr) {
                    val reason = when {
                        res.timedOut -> "shell_launch_timeout"
                        res.exitCode != 0 -> "shell_launch_exit_${res.exitCode}"
                        else -> "shell_launch_security_exception"
                    }
                    if (!isGatewayHealthy()) {
                        tripCircuitBreaker(reason, null)
                    } else {
                        onErrorLogger(
                            "Shizuku 4A shell launch failed non-fatally: $reason",
                            ShizukuRemoteExecutionException(reason),
                        )
                        recordOpFailure(PrivilegedOpClass.LAUNCH, reason, halfOpenToken)
                    }
                    delegateLaunchToStandard(trimmed, adjacent, transitionMode, target.userId, activityName)
                } else if (containsShellError(res.stdout, res.stderr)) {
                    val errDetail = ShizukuRemoteExecutionException(
                        "shell_launch_app_error for $trimmed: ${res.stdout.ifBlank { res.stderr }.take(200)}",
                    )
                    onErrorLogger("Shizuku 4A shell launch error (non-fatal)", errDetail)
                    recordOpNeutralChannelAlive(PrivilegedOpClass.LAUNCH, halfOpenToken)
                    delegateLaunchToStandard(trimmed, adjacent, transitionMode, target.userId, activityName)
                } else {
                    recordOpSuccess(PrivilegedOpClass.LAUNCH, halfOpenToken)
                    updateActiveBackend(ShizukuBackendKind.SHELL_FALLBACK)
                    LaunchAppResult.Launched(usedPrivilegedBypass = true)
                }
            } catch (t: Throwable) {
                val chain = causalChain(t)
                rethrowVmErrors(chain)
                if (isCrossProfileRestrictedFailure(target.userId, chain)) {
                    onErrorLogger(
                        "Cross-profile shell launch exception for ${target.packageName}@u${target.userId}",
                        t,
                    )
                    recordOpNeutralChannelAlive(PrivilegedOpClass.LAUNCH, halfOpenToken)
                } else {
                    val reason = reasonFromChain(chain)
                    if (hasDeadBinderFailure(chain) || !isGatewayHealthy()) {
                        tripCircuitBreaker(reason, t, autoRecoveryEligible = !hasLinkageFailure(chain))
                    } else {
                        onErrorLogger("Shizuku 4A shell launch threw non-fatally: $reason", t)
                        recordOpFailure(PrivilegedOpClass.LAUNCH, reason, halfOpenToken)
                    }
                }
                delegateLaunchToStandard(trimmed, adjacent, transitionMode, target.userId, activityName)
            }
        } finally {
            releaseHalfOpenProbeIfUnresolved(PrivilegedOpClass.LAUNCH, halfOpenToken)
        }
    }

    override fun queryRunningPackages(): Set<String> =
        queryRunningTasksSnapshot().runningPackages

    override fun invalidateRunningTasksCache() {
        synchronized(stateLock) {
            invalidateRunningTasksCacheLocked()
        }
    }

    private fun invalidateRunningTasksCacheLocked() {
        runningTasksCacheEpoch++
        runningTasksCacheValid = false
        val prev = cachedRunningTasksSnapshot
        if (prev.topTaskPackage != null ||
            prev.isTopTaskVisible ||
            prev.topTaskIsWebApkHost ||
            prev.topTaskIsHostedStub ||
            prev.topTaskIsExplicitHostOwn ||
            prev.visibleApps.isNotEmpty()
        ) {
            cachedRunningTasksSnapshot = RunningTasksSnapshot(
                runningPackages = prev.runningPackages,
                taskIdsByPackage = prev.taskIdsByPackage,
                topTaskPackage = null,
                capturedAtUptimeMs = prev.capturedAtUptimeMs,
                isTopTaskVisible = false,
                runningApps = prev.runningApps,
                taskIdsByApp = prev.taskIdsByApp,
                topTaskUserId = AppProfileKey.PERSONAL_USER_ID,
                topTaskIsWebApkHost = false,
                visibleApps = emptySet(),
                topTaskIsHostedStub = false,
                topTaskIsExplicitHostOwn = false,
            )
        }
    }

    override fun queryRunningTasksSnapshot(): RunningTasksSnapshot {
        if (publishedCapabilityState !is PrivilegedCapabilityState.ShizukuReady) {
            return RunningTasksSnapshot()
        }
        val startEpoch: Long
        val startCacheEpoch: Long
        val queryStartedAtUptimeMs: Long
        val halfOpenToken: Long
        synchronized(stateLock) {
            if (!isOptInEnabled || isCircuitOpen || publishedCapabilityState !is PrivilegedCapabilityState.ShizukuReady) {
                return RunningTasksSnapshot()
            }
            if (runningTasksCacheValid) {
                val age = clock.nowUptimeMs() - cachedRunningTasksSnapshot.capturedAtUptimeMs
                if (age in 0L until runningTasksTtlMs) {
                    return cachedRunningTasksSnapshot
                }
            }
            startEpoch = stateEpoch
            startCacheEpoch = runningTasksCacheEpoch
            queryStartedAtUptimeMs = clock.nowUptimeMs().coerceAtLeast(0L)
            val admission = tryAcquireOpLocked(PrivilegedOpClass.RUNNING_TASKS, queryStartedAtUptimeMs)
            if (admission is OpAdmission.ShortCircuited) {
                return nonAuthoritativeFallbackSnapshotLocked(startEpoch)
            }
            halfOpenToken = (admission as OpAdmission.Allowed).halfOpenToken
        }

        try {
            val binderFailure = try {
                val tasks = binderPort.getRunningTasks(MAX_RUNNING_TASKS_QUERY)
                val snap = buildSnapshotFromTasks(tasks, queryStartedAtUptimeMs)
                return if (commitRunningTasksCache(snap, ShizukuBackendKind.BINDER, startEpoch, startCacheEpoch, halfOpenToken)) {
                    snap
                } else {
                    snapshotAfterDiscardedCommit(startEpoch)
                }
            } catch (t: Throwable) {
                t
            }

            val binderChain = causalChain(binderFailure)
            rethrowVmErrors(binderChain)
            if (hasDeadBinderFailure(binderChain)) {
                tripCircuitBreaker(reasonFromChain(binderChain), binderFailure)
                return RunningTasksSnapshot(isAuthoritative = false)
            }
            if (!isBinderFallbackEligible(binderChain)) {
                val reason = reasonFromChain(binderChain)
                if (!isGatewayHealthy()) {
                    tripCircuitBreaker(reason, binderFailure, autoRecoveryEligible = !hasLinkageFailure(binderChain))
                    return RunningTasksSnapshot(isAuthoritative = false)
                }
                onErrorLogger("Shizuku 4B Binder query failed non-fatally: $reason", binderFailure)
                recordOpFailure(PrivilegedOpClass.RUNNING_TASKS, reason, halfOpenToken)
                return nonAuthoritativeFallbackSnapshot(startEpoch)
            }

            val shell = shellPort
            if (shell == null) {
                val reason = reasonFromChain(binderChain)
                onErrorLogger("Shizuku 4B shell port unavailable after Binder restriction", binderFailure)
                recordOpFailure(PrivilegedOpClass.RUNNING_TASKS, reason, halfOpenToken)
                return nonAuthoritativeFallbackSnapshot(startEpoch)
            }

            return try {
                val primaryRes = shell.executeCommand(listOf("dumpsys", "activity", "recents"), shellTimeoutMs)
                val secondaryRes = if (!primaryRes.timedOut && (primaryRes.exitCode != 0 || primaryRes.stdout.isBlank())) {
                    shell.executeCommand(listOf("cmd", "activity", "stack", "list"), shellTimeoutMs)
                } else {
                    null
                }
                val winningRes = when {
                    !primaryRes.timedOut && primaryRes.exitCode == 0 && primaryRes.stdout.isNotBlank() -> primaryRes
                    secondaryRes != null && !secondaryRes.timedOut && secondaryRes.exitCode == 0 -> secondaryRes
                    !primaryRes.timedOut && primaryRes.exitCode == 0 -> primaryRes
                    else -> null
                }
                if (winningRes == null) {
                    val reason = if (primaryRes.timedOut) {
                        "shell_recents_timeout"
                    } else {
                        "shell_recents_exit_${primaryRes.exitCode}_stack_${secondaryRes?.exitCode ?: -1}"
                    }
                    if (!isGatewayHealthy()) {
                        tripCircuitBreaker(reason, null)
                        RunningTasksSnapshot(isAuthoritative = false)
                    } else {
                        onErrorLogger("Shizuku 4B shell query failed non-fatally", ShizukuRemoteExecutionException(reason))
                        recordOpFailure(PrivilegedOpClass.RUNNING_TASKS, reason, halfOpenToken)
                        nonAuthoritativeFallbackSnapshot(startEpoch)
                    }
                } else {
                    val parsedTasks = parseShellStackList(winningRes.stdout, isHostedStubInstalled)
                    val snap = buildSnapshotFromTasks(parsedTasks, queryStartedAtUptimeMs)
                    if (commitRunningTasksCache(snap, ShizukuBackendKind.SHELL_FALLBACK, startEpoch, startCacheEpoch, halfOpenToken)) {
                        snap
                    } else {
                        snapshotAfterDiscardedCommit(startEpoch)
                    }
                }
            } catch (t: Throwable) {
                val chain = causalChain(t)
                rethrowVmErrors(chain)
                val reason = reasonFromChain(chain)
                if (hasDeadBinderFailure(chain) || !isGatewayHealthy()) {
                    tripCircuitBreaker(reason, t, autoRecoveryEligible = !hasLinkageFailure(chain))
                    RunningTasksSnapshot(isAuthoritative = false)
                } else {
                    onErrorLogger("Shizuku 4B shell query threw non-fatally", t)
                    recordOpFailure(PrivilegedOpClass.RUNNING_TASKS, reason, halfOpenToken)
                    nonAuthoritativeFallbackSnapshot(startEpoch)
                }
            }
        } finally {
            releaseHalfOpenProbeIfUnresolved(PrivilegedOpClass.RUNNING_TASKS, halfOpenToken)
        }
    }

    override fun closeApp(packageName: String, taskId: Int?): CloseAppResult =
        closeApp(packageName, taskId, AppProfileKey.PERSONAL_USER_ID)

    override fun closeApp(packageName: String, taskId: Int?, userId: Int): CloseAppResult {
        val trimmed = packageName.trim()
        if (trimmed.isEmpty()) {
            return CloseAppResult.FailedSafe(packageName, "blank_package_name")
        }
        if (userId < 0) {
            return CloseAppResult.FailedSafe(trimmed, "invalid_user_id")
        }
        if (publishedCapabilityState !is PrivilegedCapabilityState.ShizukuReady) {
            return CloseAppResult.UnsupportedInStandardMode(trimmed)
        }
        val homePackages = runCatching { homePackagesProvider() }.getOrDefault(emptySet())
        if (trimmed == ownPackageName ||
            trimmed == SYSTEM_UI_PACKAGE ||
            trimmed == ANDROID_FRAMEWORK_PACKAGE ||
            trimmed == SHIZUKU_MANAGER_PACKAGE ||
            trimmed in homePackages
        ) {
            return CloseAppResult.FailedSafe(trimmed, "protected_package")
        }
        if (!PackageTokenValidator.isValidPackageName(trimmed)) {
            return CloseAppResult.FailedSafe(trimmed, "invalid_package_token")
        }

        val targetKey = AppProfileKey(trimmed, userId)
        val isHostedStub = HostedAppIdentityResolver.isKnownStubPackage(trimmed)
        if (!isHostedStub) {
            val effectiveTaskId = taskId?.takeIf { it >= 0 }
                ?: cachedRunningTasksSnapshot.taskIdsByApp[targetKey]
                ?: if (userId == AppProfileKey.PERSONAL_USER_ID) {
                    cachedRunningTasksSnapshot.taskIdsByPackage[trimmed]
                } else {
                    null
                }
            val (forceStopBackend, forceStopFailure) = executeForceStopPackage(trimmed, userId, targetKey)
            if (forceStopFailure != null) {
                return forceStopFailure
            }
            val resolvedForceBackend = forceStopBackend ?: ShizukuBackendKind.BINDER
            synchronized(stateLock) {
                if (!isCircuitOpen && publishedCapabilityState is PrivilegedCapabilityState.ShizukuReady) {
                    activeBackend = resolvedForceBackend
                }
                invalidateCacheRemovingAppLocked(targetKey)
            }
            var removedFromRecents = false
            var resolvedBackend = resolvedForceBackend
            if (effectiveTaskId != null && effectiveTaskId >= 0 && removeTaskSupportedFlag) {
                val (removed, removeBackend) = executeRemoveTask(effectiveTaskId, userId, targetKey)
                removedFromRecents = removed
                if (removeBackend != null) {
                    resolvedBackend = removeBackend
                }
            }
            synchronized(stateLock) {
                if (!isCircuitOpen && publishedCapabilityState is PrivilegedCapabilityState.ShizukuReady) {
                    activeBackend = resolvedBackend
                }
                publishSnapshotLocked()
            }
            return CloseAppResult.Closed(removedFromRecents = removedFromRecents)
        }

        // Hosted stub close path (fail-closed): always query fresh 4B first to avoid stale taskId
        // and to detect tasks already dismissed via Back/Recents without force-stopping GSA/GMS.
        invalidateRunningTasksCache()
        val freshSnap = queryRunningTasksSnapshot()
        if (publishedCapabilityState !is PrivilegedCapabilityState.ShizukuReady || isCircuitOpen) {
            return CloseAppResult.FailedSafe(trimmed, circuitTripReason ?: "hosted_task_query_failed")
        }
        val refreshCommitted = freshSnap.isAuthoritative && synchronized(stateLock) { runningTasksCacheValid }
        val liveTid = freshSnap.taskIdsByApp[targetKey]?.takeIf { it >= 0 }
        val effectiveTaskId: Int?
        var confirmedAbsentInFresh4b: Boolean
        if (refreshCommitted) {
            effectiveTaskId = liveTid
            confirmedAbsentInFresh4b = liveTid == null && targetKey !in freshSnap.runningApps
        } else {
            effectiveTaskId = taskId?.takeIf { it >= 0 }
            confirmedAbsentInFresh4b = false
        }

        val (forceStopBackend, forceStopFailure) = executeForceStopPackage(trimmed, userId, targetKey)
        if (forceStopFailure != null) {
            return forceStopFailure
        }

        var resolvedBackend = forceStopBackend ?: ShizukuBackendKind.BINDER
        var removedFromRecents = false
        if (effectiveTaskId != null && effectiveTaskId >= 0 && removeTaskSupportedFlag) {
            val (removed, removeBackend) = executeRemoveTask(effectiveTaskId, userId, targetKey)
            removedFromRecents = removed
            if (removeBackend != null) {
                resolvedBackend = removeBackend
            }
            if (!removedFromRecents &&
                removeTaskSupportedFlag &&
                publishedCapabilityState is PrivilegedCapabilityState.ShizukuReady &&
                !isCircuitOpen
            ) {
                invalidateRunningTasksCache()
                val verifySnap = queryRunningTasksSnapshot()
                val verifyCommitted = verifySnap.isAuthoritative && synchronized(stateLock) { runningTasksCacheValid }
                if (verifyCommitted) {
                    val retryTid = verifySnap.taskIdsByApp[targetKey]?.takeIf { it >= 0 }
                    if (targetKey !in verifySnap.runningApps && retryTid == null) {
                        confirmedAbsentInFresh4b = true
                    } else if (retryTid != null && retryTid != effectiveTaskId && removeTaskSupportedFlag) {
                        val (retryRemoved, retryBackend) = executeRemoveTask(retryTid, userId, targetKey)
                        if (retryRemoved) {
                            removedFromRecents = true
                        }
                        if (retryBackend != null) {
                            resolvedBackend = retryBackend
                        }
                    }
                }
            }
        }

        return if (removedFromRecents || confirmedAbsentInFresh4b) {
            synchronized(stateLock) {
                if (!isCircuitOpen && publishedCapabilityState is PrivilegedCapabilityState.ShizukuReady) {
                    activeBackend = resolvedBackend
                }
                invalidateCacheRemovingAppLocked(targetKey)
                publishSnapshotLocked()
            }
            CloseAppResult.Closed(removedFromRecents = removedFromRecents)
        } else {
            synchronized(stateLock) {
                if (!isCircuitOpen && publishedCapabilityState is PrivilegedCapabilityState.ShizukuReady) {
                    activeBackend = resolvedBackend
                }
                invalidateRunningTasksCacheLocked()
                publishSnapshotLocked()
            }
            CloseAppResult.FailedSafe(trimmed, "hosted_task_remove_failed")
        }
    }

    private fun executeForceStopPackage(
        trimmedPkg: String,
        userId: Int,
        targetKey: AppProfileKey,
    ): Pair<ShizukuBackendKind?, CloseAppResult.FailedSafe?> {
        val admission = tryAcquireOp(PrivilegedOpClass.FORCE_STOP)
        if (admission is OpAdmission.ShortCircuited) {
            return null to CloseAppResult.FailedSafe(trimmedPkg, admission.reason)
        }
        val halfOpenToken = (admission as OpAdmission.Allowed).halfOpenToken

        try {
            var forceStopBackend: ShizukuBackendKind? = null
            val forceStopError = try {
                val stopped = binderPort.forceStopPackage(trimmedPkg, userId)
                if (stopped) {
                    forceStopBackend = ShizukuBackendKind.BINDER
                    null
                } else {
                    ShizukuRemoteExecutionException("forceStopPackage returned false")
                }
            } catch (t: Throwable) {
                t
            }

            if (forceStopError == null) {
                recordOpSuccess(PrivilegedOpClass.FORCE_STOP, halfOpenToken)
                return forceStopBackend to null
            }

            val chain = causalChain(forceStopError)
            rethrowVmErrors(chain)
            if (isCrossProfileRestrictedFailure(userId, chain)) {
                onErrorLogger("Cross-profile forceStop restricted for ${targetKey.toDiagnosticToken()}", forceStopError)
                recordOpNeutralChannelAlive(PrivilegedOpClass.FORCE_STOP, halfOpenToken)
                return null to CloseAppResult.FailedSafe(trimmedPkg, CROSS_PROFILE_RESTRICTED_REASON)
            }
            if (hasDeadBinderFailure(chain)) {
                val reason = reasonFromChain(chain)
                tripCircuitBreaker(reason, forceStopError)
                return null to CloseAppResult.FailedSafe(trimmedPkg, reason)
            }
            if (!isBinderFallbackEligible(chain)) {
                val reason = reasonFromChain(chain)
                if (!isGatewayHealthy()) {
                    tripCircuitBreaker(reason, forceStopError, autoRecoveryEligible = !hasLinkageFailure(chain))
                } else {
                    onErrorLogger("Shizuku 4C forceStop failed non-fatally: $reason", forceStopError)
                    recordOpFailure(PrivilegedOpClass.FORCE_STOP, reason, halfOpenToken)
                }
                return null to CloseAppResult.FailedSafe(trimmedPkg, reason)
            }
            val shell = shellPort
            if (shell == null) {
                val reason = reasonFromChain(chain)
                tripCircuitBreaker(reason, forceStopError, autoRecoveryEligible = false)
                return null to CloseAppResult.FailedSafe(trimmedPkg, reason)
            }
            val shellOutcome = try {
                val res = shell.executeCommand(
                    listOf("cmd", "activity", "force-stop", "--user", userId.toString(), trimmedPkg),
                    shellTimeoutMs,
                )
                if (!res.timedOut && isCrossProfileRestrictedFailure(userId, emptyList(), res)) {
                    onErrorLogger(
                        "Cross-profile shell forceStop denied for ${targetKey.toDiagnosticToken()}",
                        ShizukuRemoteExecutionException(
                            res.stderr.ifBlank { res.stdout }.ifBlank { CROSS_PROFILE_RESTRICTED_REASON }.take(200),
                        ),
                    )
                    recordOpNeutralChannelAlive(PrivilegedOpClass.FORCE_STOP, halfOpenToken)
                    CloseAppResult.FailedSafe(trimmedPkg, CROSS_PROFILE_RESTRICTED_REASON)
                } else if (!res.timedOut && res.exitCode == 0) {
                    recordOpSuccess(PrivilegedOpClass.FORCE_STOP, halfOpenToken)
                    forceStopBackend = ShizukuBackendKind.SHELL_FALLBACK
                    null
                } else {
                    val reason = if (res.timedOut) {
                        "shell_force_stop_timeout"
                    } else {
                        "shell_force_stop_exit_${res.exitCode}"
                    }
                    if (!isGatewayHealthy()) {
                        tripCircuitBreaker(reason, null)
                    } else {
                        onErrorLogger(
                            "Shizuku 4C shell forceStop failed non-fatally: $reason",
                            ShizukuRemoteExecutionException(reason),
                        )
                        recordOpFailure(PrivilegedOpClass.FORCE_STOP, reason, halfOpenToken)
                    }
                    CloseAppResult.FailedSafe(trimmedPkg, reason)
                }
            } catch (t: Throwable) {
                val sChain = causalChain(t)
                rethrowVmErrors(sChain)
                if (isCrossProfileRestrictedFailure(userId, sChain)) {
                    onErrorLogger("Cross-profile shell forceStop exception for ${targetKey.toDiagnosticToken()}", t)
                    recordOpNeutralChannelAlive(PrivilegedOpClass.FORCE_STOP, halfOpenToken)
                    CloseAppResult.FailedSafe(trimmedPkg, CROSS_PROFILE_RESTRICTED_REASON)
                } else {
                    val reason = reasonFromChain(sChain)
                    if (hasDeadBinderFailure(sChain) || !isGatewayHealthy()) {
                        tripCircuitBreaker(reason, t, autoRecoveryEligible = !hasLinkageFailure(sChain))
                    } else {
                        onErrorLogger("Shizuku 4C shell forceStop threw non-fatally: $reason", t)
                        recordOpFailure(PrivilegedOpClass.FORCE_STOP, reason, halfOpenToken)
                    }
                    CloseAppResult.FailedSafe(trimmedPkg, reason)
                }
            }
            return if (shellOutcome != null) {
                null to shellOutcome
            } else {
                forceStopBackend to null
            }
        } finally {
            releaseHalfOpenProbeIfUnresolved(PrivilegedOpClass.FORCE_STOP, halfOpenToken)
        }
    }

    private fun executeRemoveTask(
        effectiveTaskId: Int,
        userId: Int,
        targetKey: AppProfileKey,
    ): Pair<Boolean, ShizukuBackendKind?> {
        val admission = tryAcquireOp(PrivilegedOpClass.REMOVE_TASK)
        if (admission is OpAdmission.ShortCircuited) {
            return false to null
        }
        val halfOpenToken = (admission as OpAdmission.Allowed).halfOpenToken

        try {
            var removedFromRecents = false
            var backendUsed: ShizukuBackendKind? = null
            val removeErr = try {
                removedFromRecents = binderPort.removeTask(effectiveTaskId)
                null
            } catch (t: Throwable) {
                t
            }
            if (removeErr == null) {
                recordOpSuccess(PrivilegedOpClass.REMOVE_TASK, halfOpenToken)
                return removedFromRecents to null
            }
            val rChain = causalChain(removeErr)
            rethrowVmErrors(rChain)
            if (isCrossProfileRestrictedFailure(userId, rChain)) {
                onErrorLogger(
                    "Cross-profile removeTask restricted for ${targetKey.toDiagnosticToken()}",
                    removeErr,
                )
                recordOpNeutralChannelAlive(PrivilegedOpClass.REMOVE_TASK, halfOpenToken)
            } else if (hasDeadBinderFailure(rChain)) {
                tripCircuitBreaker(reasonFromChain(rChain), removeErr)
            } else if (isBinderFallbackEligible(rChain)) {
                val shell = shellPort
                if (shell != null) {
                    try {
                        val res = shell.executeCommand(
                            listOf("cmd", "activity", "stack", "remove", effectiveTaskId.toString()),
                            shellTimeoutMs,
                        )
                        if (!res.timedOut && res.exitCode == 0) {
                            recordOpSuccess(PrivilegedOpClass.REMOVE_TASK, halfOpenToken)
                            removedFromRecents = true
                            backendUsed = ShizukuBackendKind.SHELL_FALLBACK
                        } else if (!res.timedOut && isCrossProfileRestrictedFailure(userId, emptyList(), res)) {
                            onErrorLogger(
                                "Cross-profile shell removeTask denied for ${targetKey.toDiagnosticToken()}",
                                ShizukuRemoteExecutionException(
                                    res.stderr.ifBlank { res.stdout }.ifBlank { CROSS_PROFILE_RESTRICTED_REASON }.take(200),
                                ),
                            )
                            recordOpNeutralChannelAlive(PrivilegedOpClass.REMOVE_TASK, halfOpenToken)
                        } else if (res.timedOut) {
                            val reason = "shell_remove_task_timeout"
                            if (!isGatewayHealthy()) {
                                tripCircuitBreaker(reason, null)
                            } else {
                                onErrorLogger(
                                    "Shizuku 4C shell removeTask timed out non-fatally",
                                    ShizukuRemoteExecutionException(reason),
                                )
                                recordOpFailure(PrivilegedOpClass.REMOVE_TASK, reason, halfOpenToken)
                            }
                        } else {
                            markRemoveTaskUnsupported()
                            recordOpNeutralChannelAlive(PrivilegedOpClass.REMOVE_TASK, halfOpenToken)
                        }
                    } catch (t: Throwable) {
                        val sChain = causalChain(t)
                        rethrowVmErrors(sChain)
                        if (isCrossProfileRestrictedFailure(userId, sChain)) {
                            onErrorLogger(
                                "Cross-profile shell removeTask exception for ${targetKey.toDiagnosticToken()}",
                                t,
                            )
                            recordOpNeutralChannelAlive(PrivilegedOpClass.REMOVE_TASK, halfOpenToken)
                        } else {
                            val reason = reasonFromChain(sChain)
                            if (hasDeadBinderFailure(sChain) || !isGatewayHealthy()) {
                                tripCircuitBreaker(reason, t, autoRecoveryEligible = !hasLinkageFailure(sChain))
                            } else {
                                onErrorLogger("Shizuku 4C shell removeTask threw non-fatally: $reason", t)
                                recordOpFailure(PrivilegedOpClass.REMOVE_TASK, reason, halfOpenToken)
                                markRemoveTaskUnsupported()
                            }
                        }
                    }
                } else {
                    markRemoveTaskUnsupported()
                    recordOpNeutralChannelAlive(PrivilegedOpClass.REMOVE_TASK, halfOpenToken)
                }
            } else {
                val reason = reasonFromChain(rChain)
                if (!isGatewayHealthy()) {
                    tripCircuitBreaker(reason, removeErr, autoRecoveryEligible = !hasLinkageFailure(rChain))
                } else {
                    onErrorLogger("Shizuku 4C removeTask failed non-fatally: $reason", removeErr)
                    recordOpFailure(PrivilegedOpClass.REMOVE_TASK, reason, halfOpenToken)
                    markRemoveTaskUnsupported()
                }
            }
            return removedFromRecents to backendUsed
        } finally {
            releaseHalfOpenProbeIfUnresolved(PrivilegedOpClass.REMOVE_TASK, halfOpenToken)
        }
    }

    override fun grantWriteSecureSettingsViaShizuku(): WriteSecureSettingsGrantResult {
        val pkg = ownPackageName.trim()
        if (!PackageTokenValidator.isValidPackageName(pkg)) {
            return WriteSecureSettingsGrantResult.FailedSafe("invalid_package_token")
        }
        if (probeWriteSecureSettingsGranted()) {
            try {
                querySystemBackGestureState()
            } catch (t: Throwable) {
                rethrowVmErrors(causalChain(t))
            }
            return WriteSecureSettingsGrantResult.AlreadyGranted
        }
        val shell: ShizukuShellPort
        synchronized(stateLock) {
            if (!isOptInEnabled ||
                isCircuitOpen ||
                publishedCapabilityState !is PrivilegedCapabilityState.ShizukuReady
            ) {
                lastObservedWriteSecureSettingsGranted = false
                publishSnapshotLocked()
                return WriteSecureSettingsGrantResult.ShizukuNotReady
            }
            shell = shellPort ?: return WriteSecureSettingsGrantResult.FailedSafe("shell_port_unavailable")
            if (secureSettingsPort == null) {
                return WriteSecureSettingsGrantResult.FailedSafe("secure_settings_port_unavailable")
            }
        }

        val argv = listOf("pm", "grant", pkg, PERMISSION_WRITE_SECURE_SETTINGS)
        val res = try {
            shell.executeCommand(argv, shellTimeoutMs)
        } catch (t: Throwable) {
            val chain = causalChain(t)
            rethrowVmErrors(chain)
            val reason = reasonFromChain(chain)
            if (hasDeadBinderFailure(chain) || !isGatewayHealthy()) {
                tripCircuitBreaker(reason, t, autoRecoveryEligible = !hasLinkageFailure(chain))
            } else {
                onErrorLogger("Shizuku pm grant WRITE_SECURE_SETTINGS threw non-fatally: $reason", t)
            }
            return WriteSecureSettingsGrantResult.FailedSafe(reason)
        }

        val hasSecurityErr = res.stdout.contains("SecurityException", ignoreCase = true) ||
            res.stderr.contains("SecurityException", ignoreCase = true)
        if (res.timedOut || res.exitCode != 0 || containsShellError(res.stdout, res.stderr)) {
            val reason = when {
                res.timedOut -> "shell_pm_grant_timeout"
                res.exitCode != 0 -> "shell_pm_grant_exit_${res.exitCode}"
                hasSecurityErr -> "shell_pm_grant_security_exception"
                else -> "shell_pm_grant_error"
            }
            if (!isGatewayHealthy()) {
                tripCircuitBreaker(reason, null)
            } else {
                onErrorLogger(
                    "Shizuku pm grant WRITE_SECURE_SETTINGS failed non-fatally: $reason",
                    ShizukuRemoteExecutionException(reason),
                )
            }
            return WriteSecureSettingsGrantResult.FailedSafe(reason)
        }

        if (!probeWriteSecureSettingsGranted()) {
            return WriteSecureSettingsGrantResult.FailedSafe("permission_not_granted_after_pm_grant")
        }

        // Preserve activeBackend (do not overwrite BINDER with SHELL_FALLBACK).
        try {
            querySystemBackGestureState()
        } catch (t: Throwable) {
            rethrowVmErrors(causalChain(t))
        }
        synchronized(stateLock) {
            lastObservedWriteSecureSettingsGranted = true
            publishSnapshotLocked()
        }
        return WriteSecureSettingsGrantResult.Granted
    }

    override fun querySystemBackGestureState(): SystemBackGestureState =
        querySystemBackGestureStateInternal(
            existingHalfOpenToken = null,
            skipBackoff = false,
        )

    private fun querySystemBackGestureStateInternal(
        existingHalfOpenToken: Long?,
        skipBackoff: Boolean,
    ): SystemBackGestureState {
        val port = secureSettingsPort
        val wsGranted = probeWriteSecureSettingsGranted()
        if (wsGranted && port != null) {
            return try {
                val leftRawRaw = port.getSecureString(SETTING_BACK_GESTURE_INSET_LEFT)
                val rightRawRaw = port.getSecureString(SETTING_BACK_GESTURE_INSET_RIGHT)
                val (leftRaw, leftDisabled) = parseBackGestureInsetValue(leftRawRaw.orEmpty())
                val (rightRaw, rightDisabled) = parseBackGestureInsetValue(rightRawRaw.orEmpty())
                val observed = SystemBackGestureState(
                    leftScaleRaw = leftRaw,
                    rightScaleRaw = rightRaw,
                    isLeftDisabled = leftDisabled,
                    isRightDisabled = rightDisabled,
                    isKnown = true,
                    lastError = null,
                )
                synchronized(stateLock) {
                    lastObservedWriteSecureSettingsGranted = true
                    lastObservedSystemBackState = observed
                    systemBackStateSeq++
                    if (observed.hasAnyEdgeDisabled) {
                        managedSystemBackSuppressionActive = true
                    } else if (inFlightSuppressionWrites == 0) {
                        managedSystemBackSuppressionActive = false
                    }
                    publishSnapshotLocked()
                }
                observed
            } catch (t: Throwable) {
                val chain = causalChain(t)
                rethrowVmErrors(chain)
                val stillGranted = probeWriteSecureSettingsGranted()
                val reason = reasonFromChain(chain)
                if (isShizukuReadyForShell()) {
                    synchronized(stateLock) {
                        lastObservedWriteSecureSettingsGranted = stillGranted
                        publishSnapshotLocked()
                    }
                    return querySystemBackGestureStateViaShell(
                        existingHalfOpenToken = existingHalfOpenToken,
                        skipBackoff = skipBackoff,
                    )
                }
                onErrorLogger("SecureSettingsPort query failed without Shizuku fallback: $reason", t)
                val errState = SystemBackGestureState(isKnown = false, lastError = reason)
                synchronized(stateLock) {
                    lastObservedWriteSecureSettingsGranted = stillGranted
                    lastObservedSystemBackState = errState
                    systemBackStateSeq++
                    publishSnapshotLocked()
                }
                errState
            }
        }

        val readyForShell: Boolean
        synchronized(stateLock) {
            val changedGrant = lastObservedWriteSecureSettingsGranted != false
            lastObservedWriteSecureSettingsGranted = false
            readyForShell = isOptInEnabled &&
                !isCircuitOpen &&
                publishedCapabilityState is PrivilegedCapabilityState.ShizukuReady
            if (!readyForShell && (changedGrant || lastObservedSystemBackState != SystemBackGestureState())) {
                lastObservedSystemBackState = SystemBackGestureState()
                systemBackStateSeq++
                publishSnapshotLocked()
            } else if (changedGrant) {
                publishSnapshotLocked()
            }
        }
        if (!readyForShell) {
            return SystemBackGestureState()
        }
        return querySystemBackGestureStateViaShell(
            existingHalfOpenToken = existingHalfOpenToken,
            skipBackoff = skipBackoff,
        )
    }

    private fun querySystemBackGestureStateViaShell(
        existingHalfOpenToken: Long?,
        skipBackoff: Boolean,
    ): SystemBackGestureState {
        val startEpoch: Long
        val shell: ShizukuShellPort
        val ownsToken: Boolean
        val halfOpenToken: Long
        synchronized(stateLock) {
            if (!isOptInEnabled ||
                isCircuitOpen ||
                publishedCapabilityState !is PrivilegedCapabilityState.ShizukuReady
            ) {
                return SystemBackGestureState()
            }
            shell = shellPort ?: return lastObservedSystemBackState
            startEpoch = stateEpoch
            when {
                existingHalfOpenToken != null -> {
                    ownsToken = false
                    halfOpenToken = existingHalfOpenToken
                }
                skipBackoff -> {
                    ownsToken = false
                    halfOpenToken = 0L
                }
                else -> {
                    val admission = tryAcquireOpLocked(
                        PrivilegedOpClass.SYSTEM_BACK_SHELL,
                        clock.nowUptimeMs().coerceAtLeast(0L),
                    )
                    if (admission is OpAdmission.ShortCircuited) {
                        return SystemBackGestureState(isKnown = false, lastError = admission.reason)
                    }
                    ownsToken = true
                    halfOpenToken = (admission as OpAdmission.Allowed).halfOpenToken
                }
            }
        }

        try {
            val leftStep = readSystemBackSetting(shell, SETTING_BACK_GESTURE_INSET_LEFT, startEpoch, halfOpenToken)
            if (leftStep is SystemBackQueryStep.Failed) return leftStep.state

            val rightStep = readSystemBackSetting(shell, SETTING_BACK_GESTURE_INSET_RIGHT, startEpoch, halfOpenToken)
            if (rightStep is SystemBackQueryStep.Failed) return rightStep.state

            val leftStdout = (leftStep as SystemBackQueryStep.Success).result.stdout
            val rightStdout = (rightStep as SystemBackQueryStep.Success).result.stdout
            val (leftRaw, leftDisabled) = parseBackGestureInsetValue(leftStdout)
            val (rightRaw, rightDisabled) = parseBackGestureInsetValue(rightStdout)
            val observed = SystemBackGestureState(
                leftScaleRaw = leftRaw,
                rightScaleRaw = rightRaw,
                isLeftDisabled = leftDisabled,
                isRightDisabled = rightDisabled,
                isKnown = true,
                lastError = null,
            )
            synchronized(stateLock) {
                if (isOptInEnabled &&
                    !isCircuitOpen &&
                    publishedCapabilityState is PrivilegedCapabilityState.ShizukuReady &&
                    stateEpoch == startEpoch
                ) {
                    lastObservedSystemBackState = observed
                    systemBackStateSeq++
                    if (observed.hasAnyEdgeDisabled) {
                        managedSystemBackSuppressionActive = true
                    } else if (inFlightSuppressionWrites == 0) {
                        managedSystemBackSuppressionActive = false
                    }
                    if (activeBackend == ShizukuBackendKind.NONE) {
                        activeBackend = ShizukuBackendKind.SHELL_FALLBACK
                    }
                    if (ownsToken) {
                        recordOpSuccessLocked(PrivilegedOpClass.SYSTEM_BACK_SHELL, halfOpenToken)
                    }
                    publishSnapshotLocked()
                }
            }
            return observed
        } finally {
            if (ownsToken) {
                releaseHalfOpenProbeIfUnresolved(PrivilegedOpClass.SYSTEM_BACK_SHELL, halfOpenToken)
            }
        }
    }

    override fun setSystemBackSuppression(target: SystemBackSuppressionTarget): SystemBackMutationResult {
        val disableLeft = target == SystemBackSuppressionTarget.LEFT_ONLY ||
            target == SystemBackSuppressionTarget.BOTH_EDGES
        val disableRight = target == SystemBackSuppressionTarget.RIGHT_ONLY ||
            target == SystemBackSuppressionTarget.BOTH_EDGES
        val isSuppressingAny = disableLeft || disableRight
        val skipBackoff = (target == SystemBackSuppressionTarget.NONE)

        synchronized(systemBackMutationLock) {
            val port = secureSettingsPort
            val wsGranted = probeWriteSecureSettingsGranted()
            if (wsGranted && port != null) {
                var trackedWrite = false
                val startEpoch = synchronized(stateLock) {
                    lastObservedWriteSecureSettingsGranted = true
                    if (isSuppressingAny) {
                        managedSystemBackSuppressionActive = true
                        inFlightSuppressionWrites++
                        trackedWrite = true
                    }
                    publishSnapshotLocked()
                    stateEpoch
                }

                fun releaseTrackedWriteIfNeeded() {
                    if (trackedWrite) {
                        synchronized(stateLock) {
                            if (trackedWrite) {
                                inFlightSuppressionWrites = (inFlightSuppressionWrites - 1).coerceAtLeast(0)
                                trackedWrite = false
                            }
                        }
                    }
                }

                try {
                    val leftOutcome = executeSecureSettingsEdgeMutation(
                        port = port,
                        key = SETTING_BACK_GESTURE_INSET_LEFT,
                        disable = disableLeft,
                    )
                    if (leftOutcome != null) {
                        val stillGranted = probeWriteSecureSettingsGranted()
                        synchronized(stateLock) {
                            lastObservedWriteSecureSettingsGranted = stillGranted
                            publishSnapshotLocked()
                        }
                        if (isShizukuReadyForShell()) {
                            return executeSystemBackSuppressionViaShellLocked(
                                target = target,
                                disableLeft = disableLeft,
                                disableRight = disableRight,
                                startEpoch = startEpoch,
                                skipBackoff = skipBackoff,
                                releaseTrackedWriteIfNeeded = ::releaseTrackedWriteIfNeeded,
                            )
                        }
                        if (!disableRight) {
                            executeSecureSettingsEdgeMutation(
                                port = port,
                                key = SETTING_BACK_GESTURE_INSET_RIGHT,
                                disable = false,
                            )?.let { rightErr ->
                                onErrorLogger(
                                    "SecureSettingsPort right-edge restore failed after left error: ${rightErr.reason}",
                                    rightErr.cause ?: ShizukuRemoteExecutionException(rightErr.reason),
                                )
                            }
                        }
                        onErrorLogger(
                            "SecureSettingsPort left-edge write failed without Shizuku fallback: ${leftOutcome.reason}",
                            leftOutcome.cause ?: ShizukuRemoteExecutionException(leftOutcome.reason),
                        )
                        releaseTrackedWriteIfNeeded()
                        val readBack = querySystemBackGestureState()
                        return SystemBackMutationResult.FailedSafe(leftOutcome.reason, readBack)
                    }

                    val rightOutcome = executeSecureSettingsEdgeMutation(
                        port = port,
                        key = SETTING_BACK_GESTURE_INSET_RIGHT,
                        disable = disableRight,
                    )
                    if (rightOutcome != null) {
                        val stillGranted = probeWriteSecureSettingsGranted()
                        synchronized(stateLock) {
                            lastObservedWriteSecureSettingsGranted = stillGranted
                            publishSnapshotLocked()
                        }
                        if (isShizukuReadyForShell()) {
                            return executeRightEdgeFallbackViaShellLocked(
                                target = target,
                                disableLeft = disableLeft,
                                disableRight = disableRight,
                                startEpoch = startEpoch,
                                skipBackoff = skipBackoff,
                                releaseTrackedWriteIfNeeded = ::releaseTrackedWriteIfNeeded,
                            )
                        }
                        onErrorLogger(
                            "SecureSettingsPort right-edge write failed without Shizuku fallback: ${rightOutcome.reason}",
                            rightOutcome.cause ?: ShizukuRemoteExecutionException(rightOutcome.reason),
                        )
                        releaseTrackedWriteIfNeeded()
                        val readBack = querySystemBackGestureState()
                        return SystemBackMutationResult.FailedSafe(rightOutcome.reason, readBack)
                    }

                    releaseTrackedWriteIfNeeded()
                    val readBack = querySystemBackGestureState()
                    synchronized(stateLock) {
                        if (readBack.isKnown &&
                            readBack.isLeftDisabled == disableLeft &&
                            readBack.isRightDisabled == disableRight
                        ) {
                            managedSystemBackSuppressionActive = (target != SystemBackSuppressionTarget.NONE)
                            return SystemBackMutationResult.Applied(readBack)
                        }
                        managedSystemBackSuppressionActive = if (readBack.isKnown) {
                            readBack.hasAnyEdgeDisabled
                        } else {
                            managedSystemBackSuppressionActive || disableLeft || disableRight
                        }
                    }
                    onErrorLogger(
                        "SecureSettingsPort 4D write verification failed: settings_write_not_reflected",
                        ShizukuRemoteExecutionException("settings_write_not_reflected"),
                    )
                    return SystemBackMutationResult.FailedSafe("settings_write_not_reflected", readBack)
                } finally {
                    releaseTrackedWriteIfNeeded()
                }
            }

            // Route 2 (Shizuku shell fallback)
            val startEpoch: Long
            var trackedWrite = false
            synchronized(stateLock) {
                lastObservedWriteSecureSettingsGranted = false
                if (!isOptInEnabled ||
                    isCircuitOpen ||
                    publishedCapabilityState !is PrivilegedCapabilityState.ShizukuReady
                ) {
                    publishSnapshotLocked()
                    return SystemBackMutationResult.UnsupportedInStandardMode
                }
                if (shellPort == null) {
                    publishSnapshotLocked()
                    return SystemBackMutationResult.FailedSafe("shell_port_unavailable")
                }
                startEpoch = stateEpoch
                if (isSuppressingAny) {
                    managedSystemBackSuppressionActive = true
                    inFlightSuppressionWrites++
                    trackedWrite = true
                }
                publishSnapshotLocked()
            }

            fun releaseTrackedWriteIfNeeded() {
                if (trackedWrite) {
                    synchronized(stateLock) {
                        if (trackedWrite) {
                            inFlightSuppressionWrites = (inFlightSuppressionWrites - 1).coerceAtLeast(0)
                            trackedWrite = false
                        }
                    }
                }
            }

            return try {
                executeSystemBackSuppressionViaShellLocked(
                    target = target,
                    disableLeft = disableLeft,
                    disableRight = disableRight,
                    startEpoch = startEpoch,
                    skipBackoff = skipBackoff,
                    releaseTrackedWriteIfNeeded = ::releaseTrackedWriteIfNeeded,
                )
            } finally {
                releaseTrackedWriteIfNeeded()
            }
        }
    }

    private fun executeSystemBackSuppressionViaShellLocked(
        target: SystemBackSuppressionTarget,
        disableLeft: Boolean,
        disableRight: Boolean,
        startEpoch: Long,
        skipBackoff: Boolean,
        releaseTrackedWriteIfNeeded: () -> Unit,
    ): SystemBackMutationResult {
        val shell: ShizukuShellPort
        val halfOpenToken: Long
        synchronized(stateLock) {
            if (!isOptInEnabled) {
                return SystemBackMutationResult.UnsupportedInStandardMode
            }
            if (isCircuitOpen || publishedCapabilityState !is PrivilegedCapabilityState.ShizukuReady) {
                return SystemBackMutationResult.UnsupportedInStandardMode
            }
            shell = shellPort ?: return SystemBackMutationResult.FailedSafe("shell_port_unavailable")
            halfOpenToken = if (skipBackoff) {
                0L
            } else {
                val admission = tryAcquireOpLocked(
                    PrivilegedOpClass.SYSTEM_BACK_SHELL,
                    clock.nowUptimeMs().coerceAtLeast(0L),
                )
                if (admission is OpAdmission.ShortCircuited) {
                    return SystemBackMutationResult.FailedSafe(admission.reason, lastObservedSystemBackState)
                }
                (admission as OpAdmission.Allowed).halfOpenToken
            }
        }

        fun checkEpochForPutOrNull(): SystemBackMutationResult? {
            synchronized(stateLock) {
                if (!isOptInEnabled) {
                    return SystemBackMutationResult.UnsupportedInStandardMode
                }
                if (stateEpoch != startEpoch ||
                    isCircuitOpen ||
                    publishedCapabilityState !is PrivilegedCapabilityState.ShizukuReady
                ) {
                    return SystemBackMutationResult.FailedSafe("capability_changed_during_mutation")
                }
            }
            return null
        }

        try {
            if (disableLeft) {
                checkEpochForPutOrNull()?.let { return it }
            }
            val leftOutcome = executeSystemBackEdgeMutation(
                shell = shell,
                key = SETTING_BACK_GESTURE_INSET_LEFT,
                disable = disableLeft,
            )
            if (leftOutcome is SystemBackWriteStep.Fatal) {
                tripCircuitBreaker(leftOutcome.reason, leftOutcome.cause, autoRecoveryEligible = leftOutcome.autoRecoveryEligible)
                return SystemBackMutationResult.FailedSafe(leftOutcome.reason)
            }

            var rightOutcome: SystemBackWriteStep? = null
            val shouldRunRight = leftOutcome is SystemBackWriteStep.Success || !disableRight
            if (shouldRunRight) {
                if (disableRight) {
                    checkEpochForPutOrNull()?.let { return it }
                }
                rightOutcome = executeSystemBackEdgeMutation(
                    shell = shell,
                    key = SETTING_BACK_GESTURE_INSET_RIGHT,
                    disable = disableRight,
                )
                if (rightOutcome is SystemBackWriteStep.Fatal) {
                    tripCircuitBreaker(rightOutcome.reason, rightOutcome.cause, autoRecoveryEligible = rightOutcome.autoRecoveryEligible)
                    return SystemBackMutationResult.FailedSafe(rightOutcome.reason)
                }
            }

            val firstNonFatal = (leftOutcome as? SystemBackWriteStep.NonFatal)
                ?: (rightOutcome as? SystemBackWriteStep.NonFatal)
            if (firstNonFatal != null) {
                val cause = firstNonFatal.cause ?: ShizukuRemoteExecutionException(firstNonFatal.reason)
                onErrorLogger(
                    "Shizuku 4D settings write failed non-fatally: ${firstNonFatal.reason}",
                    cause,
                )
                recordOpFailure(PrivilegedOpClass.SYSTEM_BACK_SHELL, firstNonFatal.reason, halfOpenToken)
                releaseTrackedWriteIfNeeded()
                val readBack = querySystemBackGestureStateInternal(
                    existingHalfOpenToken = null,
                    skipBackoff = skipBackoff,
                )
                return SystemBackMutationResult.FailedSafe(firstNonFatal.reason, readBack)
            }

            releaseTrackedWriteIfNeeded()
            val readBack = querySystemBackGestureStateInternal(
                existingHalfOpenToken = halfOpenToken.takeIf { it != 0L },
                skipBackoff = skipBackoff,
            )
            synchronized(stateLock) {
                if (stateEpoch != startEpoch ||
                    !isOptInEnabled ||
                    publishedCapabilityState !is PrivilegedCapabilityState.ShizukuReady
                ) {
                    return SystemBackMutationResult.FailedSafe(
                        reason = readBack.lastError ?: "capability_lost_during_readback",
                        state = readBack,
                    )
                }
                if (readBack.isKnown &&
                    readBack.isLeftDisabled == disableLeft &&
                    readBack.isRightDisabled == disableRight
                ) {
                    recordOpSuccessLocked(PrivilegedOpClass.SYSTEM_BACK_SHELL, halfOpenToken)
                    managedSystemBackSuppressionActive = (target != SystemBackSuppressionTarget.NONE)
                    return SystemBackMutationResult.Applied(readBack)
                }
                if (readBack.isKnown) {
                    recordOpNeutralChannelAliveLocked(PrivilegedOpClass.SYSTEM_BACK_SHELL, halfOpenToken)
                    managedSystemBackSuppressionActive = readBack.hasAnyEdgeDisabled
                } else {
                    managedSystemBackSuppressionActive = managedSystemBackSuppressionActive || disableLeft || disableRight
                }
            }
            onErrorLogger(
                "Shizuku 4D settings write verification failed: settings_write_not_reflected",
                ShizukuRemoteExecutionException("settings_write_not_reflected"),
            )
            return SystemBackMutationResult.FailedSafe("settings_write_not_reflected", readBack)
        } finally {
            releaseHalfOpenProbeIfUnresolved(PrivilegedOpClass.SYSTEM_BACK_SHELL, halfOpenToken)
        }
    }

    private fun executeRightEdgeFallbackViaShellLocked(
        target: SystemBackSuppressionTarget,
        disableLeft: Boolean,
        disableRight: Boolean,
        startEpoch: Long,
        skipBackoff: Boolean,
        releaseTrackedWriteIfNeeded: () -> Unit,
    ): SystemBackMutationResult {
        val shell: ShizukuShellPort
        val halfOpenToken: Long
        synchronized(stateLock) {
            shell = shellPort ?: return SystemBackMutationResult.FailedSafe("shell_port_unavailable")
            halfOpenToken = if (skipBackoff) {
                0L
            } else {
                val admission = tryAcquireOpLocked(
                    PrivilegedOpClass.SYSTEM_BACK_SHELL,
                    clock.nowUptimeMs().coerceAtLeast(0L),
                )
                if (admission is OpAdmission.ShortCircuited) {
                    releaseTrackedWriteIfNeeded()
                    return SystemBackMutationResult.FailedSafe(admission.reason, lastObservedSystemBackState)
                }
                (admission as OpAdmission.Allowed).halfOpenToken
            }
        }
        try {
            if (disableRight) {
                synchronized(stateLock) {
                    if (!isOptInEnabled) return SystemBackMutationResult.UnsupportedInStandardMode
                    if (stateEpoch != startEpoch ||
                        isCircuitOpen ||
                        publishedCapabilityState !is PrivilegedCapabilityState.ShizukuReady
                    ) {
                        return SystemBackMutationResult.FailedSafe("capability_changed_during_mutation")
                    }
                }
            }
            val rightOutcome = executeSystemBackEdgeMutation(
                shell = shell,
                key = SETTING_BACK_GESTURE_INSET_RIGHT,
                disable = disableRight,
            )
            if (rightOutcome is SystemBackWriteStep.Fatal) {
                tripCircuitBreaker(rightOutcome.reason, rightOutcome.cause, autoRecoveryEligible = rightOutcome.autoRecoveryEligible)
                return SystemBackMutationResult.FailedSafe(rightOutcome.reason)
            }
            if (rightOutcome is SystemBackWriteStep.NonFatal) {
                val cause = rightOutcome.cause ?: ShizukuRemoteExecutionException(rightOutcome.reason)
                onErrorLogger("Shizuku 4D right-edge fallback write failed non-fatally: ${rightOutcome.reason}", cause)
                recordOpFailure(PrivilegedOpClass.SYSTEM_BACK_SHELL, rightOutcome.reason, halfOpenToken)
                releaseTrackedWriteIfNeeded()
                val readBack = querySystemBackGestureStateInternal(
                    existingHalfOpenToken = null,
                    skipBackoff = skipBackoff,
                )
                return SystemBackMutationResult.FailedSafe(rightOutcome.reason, readBack)
            }

            releaseTrackedWriteIfNeeded()
            val readBack = querySystemBackGestureStateInternal(
                existingHalfOpenToken = halfOpenToken.takeIf { it != 0L },
                skipBackoff = skipBackoff,
            )
            synchronized(stateLock) {
                if (readBack.isKnown &&
                    readBack.isLeftDisabled == disableLeft &&
                    readBack.isRightDisabled == disableRight
                ) {
                    recordOpSuccessLocked(PrivilegedOpClass.SYSTEM_BACK_SHELL, halfOpenToken)
                    managedSystemBackSuppressionActive = (target != SystemBackSuppressionTarget.NONE)
                    return SystemBackMutationResult.Applied(readBack)
                }
                if (readBack.isKnown) {
                    recordOpNeutralChannelAliveLocked(PrivilegedOpClass.SYSTEM_BACK_SHELL, halfOpenToken)
                    managedSystemBackSuppressionActive = readBack.hasAnyEdgeDisabled
                } else {
                    managedSystemBackSuppressionActive = managedSystemBackSuppressionActive || disableLeft || disableRight
                }
            }
            onErrorLogger(
                "Shizuku 4D right-edge fallback verification failed: settings_write_not_reflected",
                ShizukuRemoteExecutionException("settings_write_not_reflected"),
            )
            return SystemBackMutationResult.FailedSafe("settings_write_not_reflected", readBack)
        } finally {
            releaseHalfOpenProbeIfUnresolved(PrivilegedOpClass.SYSTEM_BACK_SHELL, halfOpenToken)
        }
    }

    private fun executeSecureSettingsEdgeMutation(
        port: SecureSettingsPort,
        key: String,
        disable: Boolean,
    ): SystemBackWriteStep.NonFatal? = try {
        val ok = if (disable) {
            port.putSecureString(key, SETTING_BACK_GESTURE_DISABLED_VALUE)
        } else {
            port.deleteSecureSetting(key)
        }
        if (ok) {
            null
        } else {
            val op = if (disable) "put" else "delete"
            SystemBackWriteStep.NonFatal("secure_settings_${op}_returned_false", null)
        }
    } catch (t: Throwable) {
        val chain = causalChain(t)
        rethrowVmErrors(chain)
        SystemBackWriteStep.NonFatal(reasonFromChain(chain), t)
    }

    private fun readSystemBackSetting(
        shell: ShizukuShellPort,
        key: String,
        startEpoch: Long,
        halfOpenToken: Long,
    ): SystemBackQueryStep {
        val res = try {
            shell.executeCommand(listOf("settings", "get", "secure", key), shellTimeoutMs)
        } catch (t: Throwable) {
            val chain = causalChain(t)
            rethrowVmErrors(chain)
            val reason = reasonFromChain(chain)
            if (hasDeadBinderFailure(chain) || !isGatewayHealthy()) {
                tripCircuitBreaker(reason, t, autoRecoveryEligible = !hasLinkageFailure(chain))
                return SystemBackQueryStep.Failed(SystemBackGestureState(isKnown = false, lastError = reason))
            }
            onErrorLogger("Shizuku 4D settings get threw non-fatally for $key", t)
            recordOpFailure(PrivilegedOpClass.SYSTEM_BACK_SHELL, reason, halfOpenToken)
            val errState = SystemBackGestureState(isKnown = false, lastError = reason)
            publishSystemBackErrorIfCurrentEpoch(errState, startEpoch)
            return SystemBackQueryStep.Failed(errState)
        }

        val hasSecurityErr = res.stdout.contains("SecurityException", ignoreCase = true) ||
            res.stderr.contains("SecurityException", ignoreCase = true)
        if (hasSecurityErr) {
            val reason = "shell_settings_get_security_exception"
            if (!isGatewayHealthy()) {
                tripCircuitBreaker(reason, null)
                return SystemBackQueryStep.Failed(SystemBackGestureState(isKnown = false, lastError = reason))
            }
            onErrorLogger(
                "Shizuku 4D settings get returned SecurityException with healthy gateway for $key",
                ShizukuRemoteExecutionException(reason),
            )
            recordOpFailure(PrivilegedOpClass.SYSTEM_BACK_SHELL, reason, halfOpenToken)
            val errState = SystemBackGestureState(isKnown = false, lastError = reason)
            publishSystemBackErrorIfCurrentEpoch(errState, startEpoch)
            return SystemBackQueryStep.Failed(errState)
        }

        if (res.timedOut || res.exitCode != 0 || containsShellError(res.stdout, res.stderr)) {
            val reason = when {
                res.timedOut -> "shell_settings_get_timeout"
                res.exitCode != 0 -> "shell_settings_get_exit_${res.exitCode}"
                else -> "shell_settings_get_error"
            }
            if (!isGatewayHealthy()) {
                tripCircuitBreaker(reason, null)
                return SystemBackQueryStep.Failed(SystemBackGestureState(isKnown = false, lastError = reason))
            }
            onErrorLogger(
                "Shizuku 4D settings get failed non-fatally for $key: $reason",
                ShizukuRemoteExecutionException(reason),
            )
            recordOpFailure(PrivilegedOpClass.SYSTEM_BACK_SHELL, reason, halfOpenToken)
            val errState = SystemBackGestureState(isKnown = false, lastError = reason)
            publishSystemBackErrorIfCurrentEpoch(errState, startEpoch)
            return SystemBackQueryStep.Failed(errState)
        }

        return SystemBackQueryStep.Success(res)
    }

    private fun executeSystemBackEdgeMutation(
        shell: ShizukuShellPort,
        key: String,
        disable: Boolean,
    ): SystemBackWriteStep {
        val argv = if (disable) {
            listOf("settings", "put", "secure", key, SETTING_BACK_GESTURE_DISABLED_VALUE)
        } else {
            listOf("settings", "delete", "secure", key)
        }
        val res = try {
            shell.executeCommand(argv, shellTimeoutMs)
        } catch (t: Throwable) {
            val chain = causalChain(t)
            rethrowVmErrors(chain)
            val reason = reasonFromChain(chain)
            return if (hasDeadBinderFailure(chain) || !isGatewayHealthy()) {
                SystemBackWriteStep.Fatal(reason, t, autoRecoveryEligible = !hasLinkageFailure(chain))
            } else {
                SystemBackWriteStep.NonFatal(reason, t)
            }
        }

        val hasSecurityErr = res.stdout.contains("SecurityException", ignoreCase = true) ||
            res.stderr.contains("SecurityException", ignoreCase = true)
        if (hasSecurityErr) {
            val op = if (disable) "put" else "delete"
            val reason = "shell_settings_${op}_security_exception"
            return if (!isGatewayHealthy()) {
                SystemBackWriteStep.Fatal(reason, null)
            } else {
                SystemBackWriteStep.NonFatal(reason, null)
            }
        }

        if (res.timedOut || res.exitCode != 0 || containsShellError(res.stdout, res.stderr)) {
            val op = if (disable) "put" else "delete"
            val reason = when {
                res.timedOut -> "shell_settings_${op}_timeout"
                res.exitCode != 0 -> "shell_settings_${op}_exit_${res.exitCode}"
                else -> "shell_settings_${op}_error"
            }
            return if (!isGatewayHealthy()) {
                SystemBackWriteStep.Fatal(reason, null)
            } else {
                SystemBackWriteStep.NonFatal(reason, null)
            }
        }

        return SystemBackWriteStep.Success
    }

    private fun publishSystemBackErrorIfCurrentEpoch(
        errState: SystemBackGestureState,
        startEpoch: Long,
    ) {
        synchronized(stateLock) {
            if (isOptInEnabled &&
                !isCircuitOpen &&
                publishedCapabilityState is PrivilegedCapabilityState.ShizukuReady &&
                stateEpoch == startEpoch
            ) {
                lastObservedSystemBackState = errState
                systemBackStateSeq++
                publishSnapshotLocked()
            }
        }
    }

    private fun delegateLaunchToStandard(
        packageName: String,
        adjacent: Boolean,
        transitionMode: AppLaunchTransitionMode,
        userId: Int = AppProfileKey.PERSONAL_USER_ID,
        activityName: String? = null,
    ): LaunchAppResult = if (adjacent) {
        standardFallback.launchAppAdjacent(packageName, transitionMode, userId, activityName)
    } else {
        standardFallback.launchApp(packageName, transitionMode, userId, activityName)
    }

    private fun updateActiveBackend(backend: ShizukuBackendKind) {
        synchronized(stateLock) {
            if (!isOptInEnabled || isCircuitOpen || publishedCapabilityState !is PrivilegedCapabilityState.ShizukuReady) {
                return
            }
            if (activeBackend != backend) {
                activeBackend = backend
                publishSnapshotLocked()
            }
        }
    }

    private fun markRemoveTaskUnsupported() {
        synchronized(stateLock) {
            if (removeTaskSupportedFlag) {
                removeTaskSupportedFlag = false
            }
        }
    }

    private fun commitRunningTasksCache(
        snapshot: RunningTasksSnapshot,
        backend: ShizukuBackendKind,
        expectedEpoch: Long,
        expectedCacheEpoch: Long,
        halfOpenToken: Long = 0L,
    ): Boolean {
        synchronized(stateLock) {
            if (!isOptInEnabled ||
                isCircuitOpen ||
                publishedCapabilityState !is PrivilegedCapabilityState.ShizukuReady ||
                stateEpoch != expectedEpoch ||
                runningTasksCacheEpoch != expectedCacheEpoch
            ) {
                return false
            }
            cachedRunningTasksSnapshot = snapshot
            runningTasksCacheValid = true
            activeBackend = backend
            recordOpSuccessLocked(PrivilegedOpClass.RUNNING_TASKS, halfOpenToken)
            publishSnapshotLocked()
            return true
        }
    }

    private fun nonAuthoritativeFallbackSnapshot(expectedEpoch: Long): RunningTasksSnapshot =
        synchronized(stateLock) {
            nonAuthoritativeFallbackSnapshotLocked(expectedEpoch)
        }

    private fun nonAuthoritativeFallbackSnapshotLocked(expectedEpoch: Long): RunningTasksSnapshot {
        if (!isOptInEnabled ||
            isCircuitOpen ||
            publishedCapabilityState !is PrivilegedCapabilityState.ShizukuReady ||
            stateEpoch != expectedEpoch
        ) {
            return RunningTasksSnapshot(isAuthoritative = false)
        }
        val prev = cachedRunningTasksSnapshot
        return prev.copy(
            topTaskPackage = null,
            isTopTaskVisible = false,
            topTaskUserId = AppProfileKey.PERSONAL_USER_ID,
            topTaskIsWebApkHost = false,
            visibleApps = prev.visibleApps,
            topTaskIsHostedStub = false,
            topTaskIsExplicitHostOwn = false,
            isAuthoritative = false,
        )
    }

    private fun snapshotAfterDiscardedCommit(expectedEpoch: Long): RunningTasksSnapshot {
        synchronized(stateLock) {
            if (!isOptInEnabled ||
                isCircuitOpen ||
                publishedCapabilityState !is PrivilegedCapabilityState.ShizukuReady ||
                stateEpoch != expectedEpoch
            ) {
                return RunningTasksSnapshot()
            }
            return cachedRunningTasksSnapshot
        }
    }

    private fun invalidateCacheRemovingAppLocked(appKey: AppProfileKey) {
        runningTasksCacheEpoch++
        runningTasksCacheValid = false
        val prev = cachedRunningTasksSnapshot
        if (appKey in prev.runningApps ||
            appKey in prev.taskIdsByApp ||
            prev.topTaskApp == appKey ||
            appKey in prev.visibleApps
        ) {
            val nextApps = LinkedHashSet(prev.runningApps).apply { remove(appKey) }
            val nextVisibleApps = LinkedHashSet(prev.visibleApps).apply { remove(appKey) }
            val nextAppTasks = LinkedHashMap(prev.taskIdsByApp).apply { remove(appKey) }
            val nextPkgs = nextApps.mapTo(LinkedHashSet()) { it.packageName }
            val nextPkgTasks = LinkedHashMap<String, Int>()
            for ((k, tid) in nextAppTasks) {
                if (k.userId == AppProfileKey.PERSONAL_USER_ID || k.packageName !in nextPkgTasks) {
                    nextPkgTasks[k.packageName] = tid
                }
            }
            val topRemoved = prev.topTaskApp == appKey
            val nextTop = if (topRemoved) nextApps.firstOrNull() else prev.topTaskApp
            val nextTopVisible = if (topRemoved) false else prev.isTopTaskVisible
            val nextTopWebApkHost = if (topRemoved) false else prev.topTaskIsWebApkHost
            val nextTopHostedStub = if (topRemoved) false else prev.topTaskIsHostedStub
            val nextTopExplicitHostOwn = if (topRemoved) false else prev.topTaskIsExplicitHostOwn
            cachedRunningTasksSnapshot = RunningTasksSnapshot(
                runningPackages = nextPkgs,
                taskIdsByPackage = nextPkgTasks,
                topTaskPackage = nextTop?.packageName,
                capturedAtUptimeMs = prev.capturedAtUptimeMs,
                isTopTaskVisible = nextTopVisible,
                runningApps = nextApps,
                taskIdsByApp = nextAppTasks,
                topTaskUserId = nextTop?.userId ?: AppProfileKey.PERSONAL_USER_ID,
                topTaskIsWebApkHost = nextTopWebApkHost,
                visibleApps = java.util.Collections.unmodifiableSet(nextVisibleApps),
                topTaskIsHostedStub = nextTopHostedStub,
                topTaskIsExplicitHostOwn = nextTopExplicitHostOwn,
            )
        }
    }

    private fun clearRunningTasksCacheLocked() {
        runningTasksCacheEpoch++
        cachedRunningTasksSnapshot = RunningTasksSnapshot()
        runningTasksCacheValid = false
    }

    private fun tripCircuitBreaker(
        reason: String,
        cause: Throwable?,
        autoRecoveryEligible: Boolean = true,
    ): PrivilegedCapabilityState {
        if (cause != null) {
            onErrorLogger("Shizuku circuit breaker tripped: $reason", cause)
        }
        synchronized(stateLock) {
            stateEpoch++
            clearRunningTasksCacheLocked()
            resetAllOpBudgetsLocked()
            circuitRecoveryProbeInFlight = false
            circuitRecoveryProbeToken++
            if (!lastObservedWriteSecureSettingsGranted) {
                lastObservedSystemBackState = SystemBackGestureState()
                systemBackStateSeq++
            }
            activeBackend = ShizukuBackendKind.NONE
            if (!isOptInEnabled) {
                isCircuitOpen = false
                circuitTripReason = null
                circuitAutoRecoveryEligible = true
                hasCircuitProbeTimestamp = false
                publishedCapabilityState = PrivilegedCapabilityState.StandardOnly
                publishSnapshotLocked()
                return PrivilegedCapabilityState.StandardOnly
            }
            val safeReason = reason.trim().ifEmpty { "shizuku_error" }
            if (!isCircuitOpen) {
                isCircuitOpen = true
                circuitTripCount++
                circuitAutoRecoveryEligible = autoRecoveryEligible
                lastCircuitProbeUptimeMs = clock.nowUptimeMs().coerceAtLeast(0L)
                hasCircuitProbeTimestamp = true
            } else if (!autoRecoveryEligible) {
                circuitAutoRecoveryEligible = false
            }
            circuitTripReason = safeReason
            val degraded = PrivilegedCapabilityState.Degraded(safeReason)
            publishedCapabilityState = degraded
            publishSnapshotLocked()
            return degraded
        }
    }

    private fun publishSnapshotLocked() {
        val cap = publishedCapabilityState
        val cachedCount = if (cap is PrivilegedCapabilityState.ShizukuReady) {
            cachedRunningTasksSnapshot.runningApps.size
        } else {
            0
        }
        val snapshot = ShizukuDiagnosticsSnapshot(
            isHydrated = isHydratedFlag,
            isPersistenceDegraded = isPersistenceDegradedFlag,
            shizukuEnabled = isOptInEnabled,
            isManagerInstalled = lastObservedInstalled,
            isBinderAlive = lastObservedBinderAlive,
            permissionStatus = lastObservedPermStatus,
            capabilityState = cap,
            activeBackend = activeBackend,
            isCircuitBreakerOpen = isCircuitOpen,
            circuitTripReason = circuitTripReason,
            circuitTripCount = circuitTripCount,
            cachedRunningAppCount = cachedCount,
            removeTaskSupported = removeTaskSupportedFlag,
            systemBackState = lastObservedSystemBackState,
            isWriteSecureSettingsGranted = lastObservedWriteSecureSettingsGranted,
        )
        publishedDiagnostics = snapshot
        onCapabilityChanged(cap)
        onDiagnosticsPublished(snapshot)
    }

    private fun buildSnapshotFromTasks(
        tasks: List<ObservedRunningTask>,
        capturedAtUptimeMs: Long,
    ): RunningTasksSnapshot {
        val packages = LinkedHashSet<String>(tasks.size)
        val apps = LinkedHashSet<AppProfileKey>(tasks.size)
        val visibleApps = LinkedHashSet<AppProfileKey>(tasks.size)
        val taskIds = LinkedHashMap<String, Int>(tasks.size)
        val appTaskIds = LinkedHashMap<AppProfileKey, Int>(tasks.size)
        val pkgTaskQuality = HashMap<String, Int>(tasks.size) // 3=u0+live, 2=u0, 1=live, 0=other
        val appTaskFromLive = HashMap<AppProfileKey, Boolean>(tasks.size)
        var firstVisibleLiveTask: ObservedRunningTask? = null
        var firstAnyLiveTask: ObservedRunningTask? = null
        for (task in tasks) {
            val pkg = task.packageName.trim()
            if (pkg.isEmpty() || pkg == ownPackageName || pkg == SYSTEM_UI_PACKAGE) {
                continue
            }
            if (!PackageTokenValidator.isValidPackageName(pkg) || task.userId < 0) {
                continue
            }
            val appKey = AppProfileKey(pkg, task.userId)
            if (task.taskId >= 0) {
                val existingAppLive = appTaskFromLive[appKey] ?: false
                if (appKey !in appTaskIds || (!existingAppLive && task.hasLiveActivities)) {
                    appTaskIds[appKey] = task.taskId
                    appTaskFromLive[appKey] = task.hasLiveActivities
                }
                val quality = (if (task.userId == AppProfileKey.PERSONAL_USER_ID) 2 else 0) +
                    (if (task.hasLiveActivities) 1 else 0)
                val existingQuality = pkgTaskQuality[pkg] ?: -1
                if (quality > existingQuality) {
                    taskIds[pkg] = task.taskId
                    pkgTaskQuality[pkg] = quality
                }
            }
            if (task.hasLiveActivities) {
                val candidate = if (pkg != task.packageName) task.copy(packageName = pkg) else task
                if (task.isVisible) {
                    if (firstVisibleLiveTask == null) {
                        firstVisibleLiveTask = candidate
                    }
                    visibleApps.add(appKey)
                }
                if (firstAnyLiveTask == null) {
                    firstAnyLiveTask = candidate
                }
                apps.add(appKey)
                packages.add(pkg)
            }
        }
        val topTask = firstVisibleLiveTask ?: firstAnyLiveTask
        val topVisible = firstVisibleLiveTask != null
        return RunningTasksSnapshot(
            runningPackages = packages,
            taskIdsByPackage = taskIds,
            topTaskPackage = topTask?.packageName,
            capturedAtUptimeMs = capturedAtUptimeMs,
            isTopTaskVisible = topVisible,
            runningApps = apps,
            taskIdsByApp = appTaskIds,
            topTaskUserId = topTask?.userId ?: AppProfileKey.PERSONAL_USER_ID,
            topTaskIsWebApkHost = topTask?.topActivityIsWebApkHost ?: false,
            visibleApps = java.util.Collections.unmodifiableSet(visibleApps),
            topTaskIsHostedStub = topTask?.topActivityIsHostedStub ?: false,
            topTaskIsExplicitHostOwn = topTask?.topActivityIsExplicitHostOwn ?: false,
        )
    }

    private fun causalChain(initialThrowable: Throwable): List<Throwable> {
        val chain = ArrayList<Throwable>(4)
        val visited = IdentityHashMap<Throwable, Boolean>()
        var current: Throwable? = initialThrowable
        var depth = 0
        while (current != null && depth < MAX_CAUSAL_CHAIN_DEPTH && visited.put(current, true) == null) {
            chain += current
            current = if (current is InvocationTargetException) {
                current.targetException ?: current.cause
            } else {
                current.cause
            }
            depth++
        }
        return chain
    }

    private fun rethrowVmErrors(chain: List<Throwable>) {
        for (i in chain.indices) {
            val node = chain[i]
            if (node is VirtualMachineError || node is ThreadDeath) {
                throw node
            }
        }
    }

    private fun isCrossProfileRestrictedFailure(
        userId: Int,
        chain: List<Throwable>,
        shellOut: ShellCommandResult? = null,
    ): Boolean {
        if (userId == AppProfileKey.PERSONAL_USER_ID) return false
        for (i in chain.indices) {
            val node = chain[i]
            if (node is ShizukuDeadBinderException || node.javaClass.simpleName == "DeadObjectException") {
                return false
            }
        }
        val hasSecurityInChain = chain.any { it is SecurityException }
        val hasSecurityInShell = shellOut != null && (
            containsCrossProfileRestrictionText(shellOut.stdout) ||
                containsCrossProfileRestrictionText(shellOut.stderr)
            )
        if (!hasSecurityInChain && !hasSecurityInShell) return false
        return runCatching {
            gateway.pingBinder() && gateway.isPermissionGranted()
        }.getOrDefault(false)
    }

    private fun hasDeadBinderFailure(chain: List<Throwable>): Boolean {
        for (i in chain.indices) {
            val node = chain[i]
            if (node is ShizukuDeadBinderException || node.javaClass.simpleName == "DeadObjectException") {
                return true
            }
        }
        return false
    }

    private fun hasLinkageFailure(chain: List<Throwable>): Boolean {
        for (i in chain.indices) {
            if (chain[i] is LinkageError) return true
        }
        return false
    }

    private fun isGatewayHealthy(): Boolean = try {
        gateway.isShizukuInstalled() && gateway.pingBinder() && gateway.isPermissionGranted()
    } catch (t: Throwable) {
        rethrowVmErrors(causalChain(t))
        false
    }

    private fun isShizukuReadyForShell(): Boolean = synchronized(stateLock) {
        isOptInEnabled &&
            !isCircuitOpen &&
            publishedCapabilityState is PrivilegedCapabilityState.ShizukuReady &&
            shellPort != null
    }

    private fun probeWriteSecureSettingsGranted(): Boolean {
        val port = secureSettingsPort ?: return false
        return try {
            port.isWriteSecureSettingsGranted()
        } catch (t: Throwable) {
            rethrowVmErrors(causalChain(t))
            false
        }
    }

    private fun syncSecureSettingsOutsideLock(): SecureSettingsSyncResult {
        val port = secureSettingsPort ?: return SecureSettingsSyncResult(granted = false)
        val granted = probeWriteSecureSettingsGranted()
        if (!granted) {
            return SecureSettingsSyncResult(granted = false)
        }
        return try {
            val leftRawRaw = port.getSecureString(SETTING_BACK_GESTURE_INSET_LEFT)
            val rightRawRaw = port.getSecureString(SETTING_BACK_GESTURE_INSET_RIGHT)
            val (leftRaw, leftDisabled) = parseBackGestureInsetValue(leftRawRaw.orEmpty())
            val (rightRaw, rightDisabled) = parseBackGestureInsetValue(rightRawRaw.orEmpty())
            SecureSettingsSyncResult(
                granted = true,
                observedState = SystemBackGestureState(
                    leftScaleRaw = leftRaw,
                    rightScaleRaw = rightRaw,
                    isLeftDisabled = leftDisabled,
                    isRightDisabled = rightDisabled,
                    isKnown = true,
                    lastError = null,
                ),
            )
        } catch (t: Throwable) {
            val chain = causalChain(t)
            rethrowVmErrors(chain)
            val stillGranted = probeWriteSecureSettingsGranted()
            val reason = reasonFromChain(chain)
            onErrorLogger("SecureSettingsPort read failed during refreshStatus: $reason", t)
            SecureSettingsSyncResult(
                granted = stillGranted,
                readErrorState = if (stillGranted) {
                    SystemBackGestureState(isKnown = false, lastError = reason)
                } else {
                    null
                },
            )
        }
    }

    private fun applySecureSettingsSyncLocked(
        wssSync: SecureSettingsSyncResult,
        preSyncSeq: Long,
    ) {
        lastObservedWriteSecureSettingsGranted = wssSync.granted
        if (systemBackStateSeq != preSyncSeq) return
        val observed = wssSync.observedState
        if (observed != null) {
            if (inFlightSuppressionWrites == 0) {
                lastObservedSystemBackState = observed
                systemBackStateSeq++
                managedSystemBackSuppressionActive = observed.hasAnyEdgeDisabled
            } else if (observed.hasAnyEdgeDisabled) {
                managedSystemBackSuppressionActive = true
            }
        } else if (wssSync.readErrorState != null) {
            if (!isOptInEnabled || isCircuitOpen || publishedCapabilityState !is PrivilegedCapabilityState.ShizukuReady) {
                lastObservedSystemBackState = wssSync.readErrorState
                systemBackStateSeq++
            }
        } else if (!wssSync.granted) {
            if (!isOptInEnabled || isCircuitOpen || publishedCapabilityState !is PrivilegedCapabilityState.ShizukuReady) {
                lastObservedSystemBackState = SystemBackGestureState()
                systemBackStateSeq++
            }
        }
    }

    private fun tryAcquireOp(opClass: PrivilegedOpClass): OpAdmission = synchronized(stateLock) {
        tryAcquireOpLocked(opClass, clock.nowUptimeMs().coerceAtLeast(0L))
    }

    private fun tryAcquireOpLocked(
        opClass: PrivilegedOpClass,
        nowUptimeMs: Long,
    ): OpAdmission {
        val budget = opBudgets[opClass.ordinal]
        if (!budget.isBackoffOpen) {
            return OpAdmission.Allowed(halfOpenToken = 0L)
        }
        val safeShellTimeout = shellTimeoutMs.coerceAtLeast(1L)
        val maxProbeLeaseMs = if (safeShellTimeout > Long.MAX_VALUE / 2L) {
            Long.MAX_VALUE
        } else {
            2L * safeShellTimeout
        }
        if (budget.halfOpenProbeInFlight) {
            val probeElapsed = nowUptimeMs - budget.halfOpenProbeStartedUptimeMs
            if (probeElapsed in 0L until maxProbeLeaseMs) {
                return OpAdmission.ShortCircuited(budget.lastReason ?: "op_backoff_active")
            }
            // Defensive lease expiry prevents permanent deadlock if a probe thread stalls or clock skews backward.
            budget.halfOpenProbeInFlight = false
        }
        val skewedBackward = budget.hasWindowStart && nowUptimeMs < budget.windowStartUptimeMs
        if (!skewedBackward && nowUptimeMs < budget.backoffUntilUptimeMs) {
            return OpAdmission.ShortCircuited(budget.lastReason ?: "op_backoff_active")
        }
        var nextToken = ++budget.halfOpenProbeToken
        if (nextToken == 0L) nextToken = ++budget.halfOpenProbeToken
        budget.halfOpenProbeInFlight = true
        budget.halfOpenProbeStartedUptimeMs = nowUptimeMs
        return OpAdmission.Allowed(halfOpenToken = nextToken)
    }

    private fun recordOpSuccess(opClass: PrivilegedOpClass, halfOpenToken: Long) {
        synchronized(stateLock) {
            recordOpSuccessLocked(opClass, halfOpenToken)
        }
    }

    private fun recordOpSuccessLocked(opClass: PrivilegedOpClass, halfOpenToken: Long) {
        val budget = opBudgets[opClass.ordinal]
        if (halfOpenToken == 0L) {
            if (budget.isBackoffOpen && budget.halfOpenProbeInFlight) return
            budget.reset()
        } else if (budget.halfOpenProbeToken == halfOpenToken) {
            budget.reset()
        }
    }

    private fun recordOpNeutralChannelAlive(opClass: PrivilegedOpClass, halfOpenToken: Long) {
        synchronized(stateLock) {
            recordOpNeutralChannelAliveLocked(opClass, halfOpenToken)
        }
    }

    private fun recordOpNeutralChannelAliveLocked(opClass: PrivilegedOpClass, halfOpenToken: Long) {
        val budget = opBudgets[opClass.ordinal]
        if (halfOpenToken != 0L && budget.halfOpenProbeToken == halfOpenToken) {
            budget.reset()
        }
    }

    private fun recordOpFailure(opClass: PrivilegedOpClass, reason: String, halfOpenToken: Long) {
        synchronized(stateLock) {
            recordOpFailureLocked(opClass, reason, clock.nowUptimeMs().coerceAtLeast(0L), halfOpenToken)
        }
    }

    private fun recordOpFailureLocked(
        opClass: PrivilegedOpClass,
        reason: String,
        nowUptimeMs: Long,
        halfOpenToken: Long,
    ) {
        val budget = opBudgets[opClass.ordinal]
        val safeReason = reason.trim().ifEmpty { "op_failure" }
        val nextBackoffUntil = if (Long.MAX_VALUE - nowUptimeMs < opBackoffCooldownMs) {
            Long.MAX_VALUE
        } else {
            nowUptimeMs + opBackoffCooldownMs
        }
        if (halfOpenToken != 0L) {
            if (budget.halfOpenProbeToken == halfOpenToken) {
                budget.halfOpenProbeInFlight = false
                budget.isBackoffOpen = true
                budget.backoffUntilUptimeMs = nextBackoffUntil
                budget.windowStartUptimeMs = nowUptimeMs
                budget.hasWindowStart = true
                budget.consecutiveFailures = opFailureThreshold
                budget.lastReason = safeReason
            }
            return
        }
        if (budget.isBackoffOpen) {
            return
        }
        val resetWindow = !budget.hasWindowStart ||
            nowUptimeMs < budget.windowStartUptimeMs ||
            (nowUptimeMs - budget.windowStartUptimeMs) > opFailureWindowMs
        if (resetWindow) {
            budget.windowStartUptimeMs = nowUptimeMs
            budget.hasWindowStart = true
            budget.consecutiveFailures = 1
        } else {
            budget.consecutiveFailures++
        }
        budget.lastReason = safeReason
        if (budget.consecutiveFailures >= opFailureThreshold) {
            budget.isBackoffOpen = true
            budget.backoffUntilUptimeMs = nextBackoffUntil
        }
    }

    private fun releaseHalfOpenProbeIfUnresolved(opClass: PrivilegedOpClass, halfOpenToken: Long) {
        if (halfOpenToken == 0L) return
        synchronized(stateLock) {
            releaseHalfOpenProbeIfUnresolvedLocked(opClass, halfOpenToken)
        }
    }

    private fun releaseHalfOpenProbeIfUnresolvedLocked(opClass: PrivilegedOpClass, halfOpenToken: Long) {
        if (halfOpenToken == 0L) return
        val budget = opBudgets[opClass.ordinal]
        if (budget.halfOpenProbeInFlight && budget.halfOpenProbeToken == halfOpenToken) {
            budget.halfOpenProbeInFlight = false
        }
    }

    private fun resetAllOpBudgetsLocked() {
        for (budget in opBudgets) {
            budget.reset()
        }
    }

    private fun isBinderFallbackEligible(chain: List<Throwable>): Boolean {
        for (i in chain.indices) {
            val node = chain[i]
            if (node is ShizukuHiddenApiRestrictedException ||
                node is LinkageError ||
                node is ShizukuRemoteExecutionException ||
                node is ClassNotFoundException ||
                node is NoSuchMethodException ||
                node is IllegalAccessException ||
                node is NoSuchFieldException ||
                node is IllegalArgumentException ||
                node is UnsupportedOperationException ||
                node.javaClass.simpleName == "BadParcelableException" ||
                node.javaClass.simpleName == "RemoteException"
            ) {
                return true
            }
        }
        return false
    }

    private fun reasonFromChain(chain: List<Throwable>): String {
        val leaf = chain.lastOrNull() ?: return "unknown_error"
        val msg = leaf.message?.trim()?.takeIf { it.isNotEmpty() }
        return if (msg != null) {
            "${leaf.javaClass.simpleName}: $msg"
        } else {
            leaf.javaClass.simpleName
        }
    }

    private sealed interface OpAdmission {
        data class Allowed(val halfOpenToken: Long) : OpAdmission
        data class ShortCircuited(val reason: String) : OpAdmission
    }

    private data class SecureSettingsSyncResult(
        val granted: Boolean,
        val observedState: SystemBackGestureState? = null,
        val readErrorState: SystemBackGestureState? = null,
    )

    private sealed interface SystemBackQueryStep {
        data class Success(val result: ShellCommandResult) : SystemBackQueryStep
        data class Failed(val state: SystemBackGestureState) : SystemBackQueryStep
    }

    private sealed interface SystemBackWriteStep {
        data object Success : SystemBackWriteStep
        data class Fatal(
            val reason: String,
            val cause: Throwable?,
            val autoRecoveryEligible: Boolean = true,
        ) : SystemBackWriteStep
        data class NonFatal(val reason: String, val cause: Throwable?) : SystemBackWriteStep
    }

    private data class ProbeOutcome(
        val installed: Boolean,
        val binderAlive: Boolean,
        val permStatus: ShizukuPermissionStatus,
        val capability: PrivilegedCapabilityState,
    )

    companion object {
        const val DEFAULT_RUNNING_TASKS_TTL_MS: Long = 2_000L
        const val DEFAULT_SHELL_TIMEOUT_MS: Long = 2_500L
        const val DEFAULT_CIRCUIT_RECOVERY_COOLDOWN_MS: Long = 3_000L
        const val DEFAULT_OP_FAILURE_THRESHOLD: Int = 3
        const val DEFAULT_OP_FAILURE_WINDOW_MS: Long = 15_000L
        const val DEFAULT_OP_BACKOFF_COOLDOWN_MS: Long = 10_000L
        const val DEFAULT_PERMISSION_REQUEST_CODE: Int = 1007
        const val MAX_RUNNING_TASKS_QUERY: Int = 32
        const val LAUNCH_FLAGS: Int = 0x10200000
        const val ADJACENT_LAUNCH_FLAGS: Int = 0x10201000
        const val NO_ANIMATION_FLAG: Int = 0x00010000
        const val POST_HOME_BYPASS_WINDOW_MS: Long = 5_500L
        const val SYSTEM_UI_PACKAGE: String = "com.android.systemui"
        const val ANDROID_FRAMEWORK_PACKAGE: String = "android"
        const val SHIZUKU_MANAGER_PACKAGE: String = "moe.shizuku.privileged.api"
        const val PERMISSION_WRITE_SECURE_SETTINGS: String = "android.permission.WRITE_SECURE_SETTINGS"
        const val SETTING_BACK_GESTURE_INSET_LEFT: String = "back_gesture_inset_scale_left"
        const val SETTING_BACK_GESTURE_INSET_RIGHT: String = "back_gesture_inset_scale_right"
        const val SETTING_BACK_GESTURE_DISABLED_VALUE: String = "-1"

        val ALLOWED_SECURE_SETTING_KEYS: Set<String> = java.util.Set.of(
            SETTING_BACK_GESTURE_INSET_LEFT,
            SETTING_BACK_GESTURE_INSET_RIGHT,
        )

        fun requireAllowedSecureSettingKey(key: String): String {
            if (key !in ALLOWED_SECURE_SETTING_KEYS) {
                throw IllegalArgumentException("Disallowed secure setting key: '$key'")
            }
            return key
        }

        fun buildAdbGrantWriteSecureSettingsCommand(
            packageName: String = "com.switchr.app",
        ): String {
            val trimmed = packageName.trim()
            require(PackageTokenValidator.isValidPackageName(trimmed)) {
                "Invalid packageName for adb grant command: '$packageName'"
            }
            return "adb shell pm grant $trimmed $PERMISSION_WRITE_SECURE_SETTINGS"
        }
        private const val WMSHELL_MOVE_TO_SIDE_STAGE_POSITION_BOTTOM_RIGHT: String = "1"
        private const val SPLIT_TASK_POLL_INTERVAL_MS: Long = 80L
        private const val SPLIT_TASK_POLL_TIMEOUT_MS: Long = 1_400L
        private const val SPLIT_TASK_POLL_MAX_STEPS: Int = 17
        private const val MAX_CAUSAL_CHAIN_DEPTH: Int = 16

        private val TASK_ID_LINE_REGEX = Regex("""\btaskId=(\d+):\s*([^\s/]+)/([^\s]+)""")
        private val TOP_ACTIVITY_COMP_REGEX = Regex("""\btopActivity=(?:ComponentInfo\{)?([^\s/}]+)/([^\s}]+)\}?""")
        private val REAL_OR_ORIG_ACTIVITY_REGEX =
            Regex("""\b(?:realActivity|origActivity|mActivityComponent)=(?:ComponentInfo\{)?([^\s/}]+)/([^\s}]+)\}?""")
        private val USER_ID_PROP_REGEX = Regex("""\buserId=(\d+)\b""")
        private val TASK_BLOCK_REGEX = Regex("""Task\{([^}]*)\}""")
        private val HASH_TASK_ID_REGEX = Regex("""#(\d+)\b""")
        private val U_TOKEN_REGEX = Regex("""\bU=(\d+)\b""")
        private val A_TOKEN_REGEX = Regex("""\bA=([^\s}]+)""")
        private val I_TOKEN_REGEX = Regex("""\bI=([^\s/}]+)/([^\s}]+)""")
        private val CMP_TOKEN_REGEX = Regex("""\bcmp=([^\s/}]+)/([^\s}]+)""")
        private val SZ_REGEX = Regex("""\bsz=(\d+)\b""")
        private val VISIBLE_REGEX = Regex("""\bvisible=(true|false)\b""")
        private val FIELD_ASSIGNED_TASK_REGEX = Regex("""[A-Za-z0-9_]+\s*=\s*Task\{""")
        internal const val CROSS_PROFILE_RESTRICTED_REASON = "cross_profile_restricted"

        private fun containsCrossProfileRestrictionText(text: String): Boolean {
            if (text.isEmpty()) return false
            return text.contains("SecurityException", ignoreCase = true) ||
                text.contains("Permission Denial", ignoreCase = true) ||
                text.contains("does not have permission to access user", ignoreCase = true) ||
                text.contains("INTERACT_ACROSS_USERS", ignoreCase = false)
        }

        private fun stripNumericUserPrefix(rawToken: String?): String? {
            val trimmed = rawToken?.trim() ?: return null
            if (trimmed.isEmpty()) return null
            val colonIdx = trimmed.indexOf(':')
            return if (colonIdx > 0 && trimmed.substring(0, colonIdx).all { it in '0'..'9' }) {
                trimmed.substring(colonIdx + 1)
            } else {
                trimmed
            }
        }

        internal fun parseBackGestureInsetValue(stdout: String): Pair<String?, Boolean> {
            val trimmed = stdout.trim()
            if (trimmed.isEmpty() || trimmed.equals("null", ignoreCase = true)) {
                return null to false
            }
            val parsed = trimmed.toFloatOrNull()
            return trimmed to (parsed != null && parsed.isFinite() && parsed <= 0f)
        }

        internal fun containsShellError(stdout: String, stderr: String): Boolean {
            val inputs = arrayOf(stdout, stderr)
            for (text in inputs) {
                if (text.isEmpty()) continue
                if (text.contains("Error:", ignoreCase = true) ||
                    text.contains("Error type ", ignoreCase = true) ||
                    text.contains("SecurityException", ignoreCase = true) ||
                    text.contains("Exception:", ignoreCase = true)
                ) {
                    return true
                }
            }
            return false
        }

        internal fun containsWmShellError(stdout: String, stderr: String): Boolean {
            if (containsShellError(stdout, stderr)) return true
            val inputs = arrayOf(stdout, stderr)
            for (text in inputs) {
                if (text.isEmpty()) continue
                if (text.contains("error", ignoreCase = true) ||
                    text.contains("exception", ignoreCase = true) ||
                    text.contains("invalid", ignoreCase = true) ||
                    text.contains("unknown", ignoreCase = true) ||
                    text.contains("failed", ignoreCase = true) ||
                    text.contains("permission denial", ignoreCase = true)
                ) {
                    return true
                }
            }
            return false
        }

        internal fun parseShellStackList(
            stdout: String,
            isHostedStubInstalled: (packageName: String, userId: Int) -> Boolean = { _, _ -> false },
        ): List<ObservedRunningTask> {
            if (stdout.isBlank()) return emptyList()
            val hasRecentTasksSection = stdout.lineSequence().any {
                it.trim().equals("Recent tasks:", ignoreCase = true)
            }
            val tasks = ArrayList<ObservedRunningTask>()
            val seenTaskIds = HashSet<Int>()
            var insideHiddenTasksBlock = false
            var inRecentTasks = !hasRecentTasksSection
            var recentHeaderIndent = 2
            var activeRecentTaskIdx = -1
            var activeRecentTaskIndent = Int.MAX_VALUE
            var activeRecentHasExplicitU = false
            var activeRecentIsWebApkPkg = false
            var activeRecentTaskSz: Int? = null
            var activeRecentBaseEligible = false
            var activeRecentSawTopActivity = false
            var activeRecentTopStubCandidate: String? = null
            var activeRecentBaseStubCandidate: String? = null
            var activeRecentFallbackHostPkg = ""

            fun resetRecentTaskContext() {
                activeRecentTaskIdx = -1
                activeRecentTaskIndent = Int.MAX_VALUE
                activeRecentHasExplicitU = false
                activeRecentIsWebApkPkg = false
                activeRecentTaskSz = null
                activeRecentBaseEligible = false
                activeRecentSawTopActivity = false
                activeRecentTopStubCandidate = null
                activeRecentBaseStubCandidate = null
                activeRecentFallbackHostPkg = ""
            }

            for (line in stdout.lineSequence()) {
                val firstNonWs = line.indexOfFirst { !it.isWhitespace() }
                if (firstNonWs < 0) continue
                val leadingSpaces = firstNonWs
                val trimmed = line.trim()

                if (insideHiddenTasksBlock) {
                    if (trimmed.contains(']')) {
                        insideHiddenTasksBlock = false
                    }
                    continue
                }
                val hiddenEqIdx = trimmed.indexOf("mHiddenTasks=", ignoreCase = true)
                if (hiddenEqIdx >= 0) {
                    val openBracket = trimmed.indexOf('[', startIndex = hiddenEqIdx)
                    if (openBracket >= 0 && trimmed.indexOf(']', startIndex = openBracket) < 0) {
                        insideHiddenTasksBlock = true
                    }
                    continue
                }
                if (trimmed.startsWith("RootTask", ignoreCase = true)) {
                    resetRecentTaskContext()
                    continue
                }

                if (hasRecentTasksSection) {
                    if (!inRecentTasks) {
                        if (trimmed.equals("Recent tasks:", ignoreCase = true)) {
                            inRecentTasks = true
                            recentHeaderIndent = leadingSpaces
                            resetRecentTaskContext()
                        }
                        continue
                    } else {
                        if (leadingSpaces <= recentHeaderIndent &&
                            !trimmed.startsWith('*') &&
                            trimmed.endsWith(':') &&
                            !trimmed.equals("Recent tasks:", ignoreCase = true)
                        ) {
                            inRecentTasks = false
                            resetRecentTaskContext()
                            continue
                        }
                        if (FIELD_ASSIGNED_TASK_REGEX.containsMatchIn(trimmed)) {
                            continue
                        }
                        val isRecentEntryLine = trimmed.startsWith("* Recent #") ||
                            trimmed.startsWith("* Task{") ||
                            (leadingSpaces <= recentHeaderIndent && trimmed.startsWith("Task{"))
                        if (!isRecentEntryLine) {
                            if (activeRecentTaskIdx >= 0 && leadingSpaces > activeRecentTaskIndent) {
                                var current = tasks[activeRecentTaskIdx]
                                val hasIntentToken = trimmed.contains("intent=", ignoreCase = true) ||
                                    trimmed.contains("baseIntent", ignoreCase = true) ||
                                    trimmed.contains("origActivity=", ignoreCase = true)
                                val topCompMatch = TOP_ACTIVITY_COMP_REGEX.find(trimmed)
                                val topPkgRaw = topCompMatch?.groupValues?.getOrNull(1)?.trim()
                                val topClsRaw = topCompMatch?.groupValues?.getOrNull(2)?.trim()
                                if (topClsRaw != null &&
                                    WebApkIdentityResolver.isWebApkHostActivityClass(topClsRaw) &&
                                    !current.topActivityIsWebApkHost
                                ) {
                                    current = current.copy(topActivityIsWebApkHost = true)
                                    tasks[activeRecentTaskIdx] = current
                                }

                                val baseMatches = REAL_OR_ORIG_ACTIVITY_REGEX.findAll(trimmed).toList()
                                val cmpMatch = if (hasIntentToken) CMP_TOKEN_REGEX.find(trimmed) else null

                                // 1. Child WebAPK / third-party base isolation
                                if (!activeRecentIsWebApkPkg) {
                                    var promotedWebApk: String? = null
                                    if (hasIntentToken && cmpMatch != null) {
                                        val cmpPkg = cmpMatch.groupValues[1].trim()
                                        if (WebApkIdentityResolver.isWebApkPackage(cmpPkg) &&
                                            PackageTokenValidator.isValidPackageName(cmpPkg)
                                        ) {
                                            promotedWebApk = cmpPkg
                                        }
                                    }
                                    if (promotedWebApk == null) {
                                        for (bm in baseMatches) {
                                            val bPkg = bm.groupValues[1].trim()
                                            if (WebApkIdentityResolver.isWebApkPackage(bPkg) &&
                                                PackageTokenValidator.isValidPackageName(bPkg)
                                            ) {
                                                promotedWebApk = bPkg
                                                break
                                            }
                                        }
                                    }
                                    if (promotedWebApk != null) {
                                        current = current.copy(
                                            packageName = promotedWebApk,
                                            topActivityIsHostedStub = false,
                                            topActivityIsExplicitHostOwn = false,
                                        )
                                        tasks[activeRecentTaskIdx] = current
                                        activeRecentIsWebApkPkg = true
                                        activeRecentBaseEligible = false
                                    } else {
                                        var thirdPartyBasePkg: String? = null
                                        for (bm in baseMatches) {
                                            val bPkg = bm.groupValues[1].trim()
                                            if (PackageTokenValidator.isValidPackageName(bPkg) &&
                                                !HostedAppIdentityResolver.isHostOrStubTaskBaseEligible(bPkg)
                                            ) {
                                                thirdPartyBasePkg = bPkg
                                                break
                                            }
                                        }
                                        if (thirdPartyBasePkg == null && hasIntentToken && cmpMatch != null) {
                                            val cmpPkg = cmpMatch.groupValues[1].trim()
                                            if (PackageTokenValidator.isValidPackageName(cmpPkg) &&
                                                !HostedAppIdentityResolver.isHostOrStubTaskBaseEligible(cmpPkg)
                                            ) {
                                                thirdPartyBasePkg = cmpPkg
                                            }
                                        }
                                        if (thirdPartyBasePkg != null) {
                                            activeRecentBaseEligible = false
                                            current = current.copy(
                                                packageName = thirdPartyBasePkg,
                                                topActivityIsHostedStub = false,
                                                topActivityIsExplicitHostOwn = false,
                                            )
                                            tasks[activeRecentTaskIdx] = current
                                        }
                                    }
                                }

                                // 2. Child userId=<uid> propagation & stub re-evaluation
                                if (!activeRecentHasExplicitU) {
                                    val childUid = USER_ID_PROP_REGEX.find(trimmed)
                                        ?.groupValues?.getOrNull(1)?.toIntOrNull()?.takeIf { it >= 0 }
                                    if (childUid != null) {
                                        activeRecentHasExplicitU = true
                                        current = current.copy(userId = childUid)
                                        if (activeRecentBaseEligible && !activeRecentIsWebApkPkg) {
                                            val stubCand = activeRecentTopStubCandidate ?: activeRecentBaseStubCandidate
                                            if (stubCand != null && !current.topActivityIsExplicitHostOwn) {
                                                current = if (PackageTokenValidator.isValidPackageName(stubCand) &&
                                                    isHostedStubInstalled(stubCand, childUid)
                                                ) {
                                                    current.copy(
                                                        packageName = stubCand,
                                                        topActivityIsHostedStub = true,
                                                        topActivityIsExplicitHostOwn = false,
                                                    )
                                                } else {
                                                    current.copy(
                                                        packageName = activeRecentFallbackHostPkg.ifEmpty { current.packageName },
                                                        topActivityIsHostedStub = false,
                                                        topActivityIsExplicitHostOwn = false,
                                                    )
                                                }
                                            }
                                        }
                                        tasks[activeRecentTaskIdx] = current
                                    }
                                }

                                // 3. Hosted stub vs explicit GSA own classification when base is eligible
                                if (activeRecentBaseEligible && !activeRecentIsWebApkPkg) {
                                    if (topCompMatch != null && topPkgRaw != null) {
                                        activeRecentSawTopActivity = true
                                        if (HostedAppIdentityResolver.isExplicitHostOwnActivityClass(topPkgRaw, topClsRaw)) {
                                            activeRecentTopStubCandidate = null
                                            if (PackageTokenValidator.isValidPackageName(topPkgRaw)) {
                                                current = current.copy(
                                                    packageName = topPkgRaw,
                                                    topActivityIsHostedStub = false,
                                                    topActivityIsExplicitHostOwn = true,
                                                )
                                                tasks[activeRecentTaskIdx] = current
                                            }
                                        } else {
                                            val topStub = topPkgRaw.takeIf { HostedAppIdentityResolver.isKnownStubPackage(it) }
                                                ?: HostedAppIdentityResolver.resolveHostedStubFromComponent(topPkgRaw, topClsRaw)
                                            if (topStub != null) {
                                                activeRecentTopStubCandidate = topStub
                                                current = if (PackageTokenValidator.isValidPackageName(topStub) &&
                                                    isHostedStubInstalled(topStub, current.userId)
                                                ) {
                                                    current.copy(
                                                        packageName = topStub,
                                                        topActivityIsHostedStub = true,
                                                        topActivityIsExplicitHostOwn = false,
                                                    )
                                                } else {
                                                    current.copy(
                                                        packageName = activeRecentFallbackHostPkg.ifEmpty { current.packageName },
                                                        topActivityIsHostedStub = false,
                                                        topActivityIsExplicitHostOwn = false,
                                                    )
                                                }
                                                tasks[activeRecentTaskIdx] = current
                                            } else {
                                                activeRecentTopStubCandidate = null
                                                val baseStub = activeRecentBaseStubCandidate
                                                current = if (baseStub != null &&
                                                    PackageTokenValidator.isValidPackageName(baseStub) &&
                                                    isHostedStubInstalled(baseStub, current.userId)
                                                ) {
                                                    current.copy(
                                                        packageName = baseStub,
                                                        topActivityIsHostedStub = true,
                                                        topActivityIsExplicitHostOwn = false,
                                                    )
                                                } else {
                                                    current.copy(
                                                        packageName = activeRecentFallbackHostPkg.ifEmpty { current.packageName },
                                                        topActivityIsHostedStub = false,
                                                        topActivityIsExplicitHostOwn = false,
                                                    )
                                                }
                                                tasks[activeRecentTaskIdx] = current
                                            }
                                        }
                                    } else if (!activeRecentSawTopActivity) {
                                        var detectedBaseStub: String? = null
                                        var detectedExplicitHostOwnPkg: String? = null
                                        for (bm in baseMatches) {
                                            val bPkg = bm.groupValues[1].trim()
                                            val bCls = bm.groupValues[2].trim()
                                            val stub = bPkg.takeIf { HostedAppIdentityResolver.isKnownStubPackage(it) }
                                                ?: HostedAppIdentityResolver.resolveHostedStubFromComponent(bPkg, bCls)
                                            if (stub != null) {
                                                detectedBaseStub = stub
                                                break
                                            }
                                            val isRealOrActivityComp = bm.value.startsWith("realActivity=") ||
                                                bm.value.startsWith("mActivityComponent=")
                                            if (isRealOrActivityComp &&
                                                HostedAppIdentityResolver.isExplicitHostOwnActivityClass(bPkg, bCls)
                                            ) {
                                                detectedExplicitHostOwnPkg = bPkg
                                            }
                                        }
                                        if (detectedBaseStub == null && hasIntentToken && cmpMatch != null) {
                                            val cPkg = cmpMatch.groupValues[1].trim()
                                            val cCls = cmpMatch.groupValues[2].trim()
                                            detectedBaseStub = cPkg.takeIf { HostedAppIdentityResolver.isKnownStubPackage(it) }
                                                ?: HostedAppIdentityResolver.resolveHostedStubFromComponent(cPkg, cCls)
                                        }
                                        if (detectedBaseStub != null) {
                                            activeRecentBaseStubCandidate = detectedBaseStub
                                            if (!current.topActivityIsExplicitHostOwn) {
                                                current = if (PackageTokenValidator.isValidPackageName(detectedBaseStub) &&
                                                    isHostedStubInstalled(detectedBaseStub, current.userId)
                                                ) {
                                                    current.copy(
                                                        packageName = detectedBaseStub,
                                                        topActivityIsHostedStub = true,
                                                        topActivityIsExplicitHostOwn = false,
                                                    )
                                                } else {
                                                    current.copy(
                                                        packageName = activeRecentFallbackHostPkg.ifEmpty { current.packageName },
                                                        topActivityIsHostedStub = false,
                                                        topActivityIsExplicitHostOwn = false,
                                                    )
                                                }
                                                tasks[activeRecentTaskIdx] = current
                                            }
                                        } else if (detectedExplicitHostOwnPkg != null &&
                                            PackageTokenValidator.isValidPackageName(detectedExplicitHostOwnPkg)
                                        ) {
                                            if (activeRecentTaskSz == null || activeRecentTaskSz!! <= 1) {
                                                current = current.copy(
                                                    packageName = detectedExplicitHostOwnPkg,
                                                    topActivityIsHostedStub = false,
                                                    topActivityIsExplicitHostOwn = true,
                                                )
                                                tasks[activeRecentTaskIdx] = current
                                            } else if (activeRecentBaseStubCandidate == null) {
                                                current = current.copy(
                                                    packageName = detectedExplicitHostOwnPkg,
                                                    topActivityIsHostedStub = false,
                                                    topActivityIsExplicitHostOwn = false,
                                                )
                                                tasks[activeRecentTaskIdx] = current
                                            }
                                        }
                                    }
                                }
                            } else {
                                resetRecentTaskContext()
                            }
                            continue
                        }
                    }
                } else {
                    if (FIELD_ASSIGNED_TASK_REGEX.containsMatchIn(trimmed) ||
                        (leadingSpaces >= 4 &&
                            !trimmed.startsWith('*') &&
                            !trimmed.startsWith("Task{") &&
                            !trimmed.startsWith("taskId="))
                    ) {
                        continue
                    }
                }

                val taskBlockMatch = TASK_BLOCK_REGEX.find(trimmed)
                if (taskBlockMatch != null) {
                    val body = taskBlockMatch.groupValues[1]
                    val tid = HASH_TASK_ID_REGEX.find(body)?.groupValues?.get(1)?.toIntOrNull()
                    if (tid != null && tid >= 0) {
                        val rawAToken = A_TOKEN_REGEX.find(body)?.groupValues?.get(1)?.trim()
                        val affinityWebApk = WebApkIdentityResolver.extractWebApkPackageFromAffinity(rawAToken)
                        val aCandidate = affinityWebApk ?: stripNumericUserPrefix(rawAToken)
                            ?.takeIf { PackageTokenValidator.isValidPackageName(it) }
                        val iMatch = I_TOKEN_REGEX.find(body)
                        val iPkg = iMatch?.groupValues?.get(1)?.trim()
                            ?.takeIf { PackageTokenValidator.isValidPackageName(it) }
                        val iCls = iMatch?.groupValues?.get(2)?.trim()
                        val cmpMatch = CMP_TOKEN_REGEX.find(trimmed)
                        val cmpPkg = cmpMatch?.groupValues?.get(1)?.trim()
                            ?.takeIf { PackageTokenValidator.isValidPackageName(it) }
                        val cmpCls = cmpMatch?.groupValues?.get(2)?.trim()
                        val topCompMatch = TOP_ACTIVITY_COMP_REGEX.find(trimmed)
                        val topPkgRaw = topCompMatch?.groupValues?.get(1)?.trim()
                        val topClsRaw = topCompMatch?.groupValues?.get(2)?.trim()
                        val headerBasePkg = affinityWebApk ?: aCandidate ?: iPkg ?: cmpPkg
                        if (headerBasePkg != null && seenTaskIds.add(tid)) {
                            val szVal = SZ_REGEX.find(body)?.groupValues?.get(1)?.toIntOrNull()
                            val hasLive = szVal == null || szVal > 0
                            val explicitVisible = VISIBLE_REGEX.find(body)?.groupValues?.get(1)?.toBooleanStrictOrNull()
                            val isVisible = hasLive && (explicitVisible ?: true)
                            val explicitUidMatch = U_TOKEN_REGEX.find(body)
                            val taskUserId = explicitUidMatch?.groupValues?.get(1)?.toIntOrNull()
                                ?.takeIf { it >= 0 }
                                ?: USER_ID_PROP_REGEX.find(trimmed)?.groupValues?.get(1)?.toIntOrNull()
                                    ?.takeIf { it >= 0 }
                                ?: AppProfileKey.PERSONAL_USER_ID
                            val isWebApkHost = WebApkIdentityResolver.isWebApkHostActivityClass(iCls) ||
                                WebApkIdentityResolver.isWebApkHostActivityClass(cmpCls) ||
                                WebApkIdentityResolver.isWebApkHostActivityClass(topClsRaw)
                            val isWebApkPkg = WebApkIdentityResolver.isWebApkPackage(headerBasePkg)

                            val resolvedPkg: String
                            val topIsHostedStub: Boolean
                            val topIsExplicitHostOwn: Boolean
                            val baseEligible: Boolean
                            val sawTop: Boolean
                            var headerTopStubCand: String? = null
                            var headerBaseStubCand: String? = null
                            var fallbackHostPkg = ""

                            if (isWebApkPkg) {
                                resolvedPkg = headerBasePkg
                                topIsHostedStub = false
                                topIsExplicitHostOwn = false
                                baseEligible = false
                                sawTop = false
                            } else if (!HostedAppIdentityResolver.isHostOrStubTaskBaseEligible(headerBasePkg) &&
                                HostedAppIdentityResolver.extractStubPackageFromAffinity(rawAToken) == null
                            ) {
                                resolvedPkg = headerBasePkg
                                topIsHostedStub = false
                                topIsExplicitHostOwn = false
                                baseEligible = false
                                sawTop = false
                            } else {
                                baseEligible = true
                                val affinityStub = HostedAppIdentityResolver.extractStubPackageFromAffinity(rawAToken)
                                val iStub = HostedAppIdentityResolver.resolveHostedStubFromComponent(iPkg, iCls)
                                val cmpStub = HostedAppIdentityResolver.resolveHostedStubFromComponent(cmpPkg, cmpCls)
                                headerBaseStubCand = listOfNotNull(
                                    aCandidate?.takeIf { HostedAppIdentityResolver.isKnownStubPackage(it) },
                                    affinityStub,
                                    iPkg?.takeIf { HostedAppIdentityResolver.isKnownStubPackage(it) },
                                    iStub,
                                    cmpPkg?.takeIf { HostedAppIdentityResolver.isKnownStubPackage(it) },
                                    cmpStub,
                                ).firstOrNull()
                                fallbackHostPkg = iPkg?.takeIf { HostedAppIdentityResolver.isKnownHostPackage(it) }
                                    ?: cmpPkg?.takeIf { HostedAppIdentityResolver.isKnownHostPackage(it) }
                                    ?: HostedAppIdentityResolver.hostPackageForStub(affinityStub)
                                    ?: HostedAppIdentityResolver.hostPackageForStub(headerBasePkg)
                                    ?: headerBasePkg

                                if (topCompMatch != null && topPkgRaw != null) {
                                    sawTop = true
                                    if (HostedAppIdentityResolver.isExplicitHostOwnActivityClass(topPkgRaw, topClsRaw) &&
                                        PackageTokenValidator.isValidPackageName(topPkgRaw)
                                    ) {
                                        resolvedPkg = topPkgRaw
                                        topIsHostedStub = false
                                        topIsExplicitHostOwn = true
                                    } else {
                                        val topStub = topPkgRaw.takeIf { HostedAppIdentityResolver.isKnownStubPackage(it) }
                                            ?: HostedAppIdentityResolver.resolveHostedStubFromComponent(topPkgRaw, topClsRaw)
                                        headerTopStubCand = topStub
                                        val chosenStub = topStub ?: headerBaseStubCand
                                        if (chosenStub != null &&
                                            PackageTokenValidator.isValidPackageName(chosenStub) &&
                                            isHostedStubInstalled(chosenStub, taskUserId)
                                        ) {
                                            resolvedPkg = chosenStub
                                            topIsHostedStub = true
                                            topIsExplicitHostOwn = false
                                        } else {
                                            resolvedPkg = fallbackHostPkg
                                            topIsHostedStub = false
                                            topIsExplicitHostOwn = false
                                        }
                                    }
                                } else {
                                    sawTop = false
                                    if (headerBaseStubCand != null &&
                                        PackageTokenValidator.isValidPackageName(headerBaseStubCand) &&
                                        isHostedStubInstalled(headerBaseStubCand, taskUserId)
                                    ) {
                                        resolvedPkg = headerBaseStubCand
                                        topIsHostedStub = true
                                        topIsExplicitHostOwn = false
                                    } else if (headerBaseStubCand == null &&
                                        (szVal == null || szVal <= 1) &&
                                        (HostedAppIdentityResolver.isExplicitHostOwnActivityClass(iPkg, iCls) ||
                                            HostedAppIdentityResolver.isExplicitHostOwnActivityClass(cmpPkg, cmpCls))
                                    ) {
                                        resolvedPkg = fallbackHostPkg
                                        topIsHostedStub = false
                                        topIsExplicitHostOwn = true
                                    } else {
                                        resolvedPkg = fallbackHostPkg
                                        topIsHostedStub = false
                                        topIsExplicitHostOwn = false
                                    }
                                }
                            }

                            if (PackageTokenValidator.isValidPackageName(resolvedPkg)) {
                                tasks += ObservedRunningTask(
                                    taskId = tid,
                                    packageName = resolvedPkg,
                                    isVisible = isVisible,
                                    hasLiveActivities = hasLive,
                                    userId = taskUserId,
                                    topActivityIsWebApkHost = isWebApkHost,
                                    topActivityIsHostedStub = topIsHostedStub,
                                    topActivityIsExplicitHostOwn = topIsExplicitHostOwn,
                                )
                                activeRecentTaskIdx = tasks.lastIndex
                                activeRecentTaskIndent = leadingSpaces
                                activeRecentHasExplicitU = explicitUidMatch != null
                                activeRecentIsWebApkPkg = isWebApkPkg
                                activeRecentTaskSz = szVal
                                activeRecentBaseEligible = baseEligible
                                activeRecentSawTopActivity = sawTop
                                activeRecentTopStubCandidate = headerTopStubCand
                                activeRecentBaseStubCandidate = headerBaseStubCand
                                activeRecentFallbackHostPkg = fallbackHostPkg
                                continue
                            }
                        }
                    }
                    resetRecentTaskContext()
                }
                val legacyMatch = TASK_ID_LINE_REGEX.find(trimmed) ?: continue
                val tid = legacyMatch.groupValues[1].toIntOrNull() ?: continue
                val taskPkgRaw = legacyMatch.groupValues[2].trim()
                val taskClsRaw = legacyMatch.groupValues[3].trim()
                val topCompMatch = TOP_ACTIVITY_COMP_REGEX.find(trimmed)
                val topPkgRaw = topCompMatch?.groupValues?.get(1)?.trim()
                val topClsRaw = topCompMatch?.groupValues?.get(2)?.trim()
                val taskUserId = USER_ID_PROP_REGEX.find(trimmed)?.groupValues?.get(1)?.toIntOrNull()
                    ?.takeIf { it >= 0 }
                    ?: AppProfileKey.PERSONAL_USER_ID
                val isWebApkHost = WebApkIdentityResolver.isWebApkHostActivityClass(topClsRaw) ||
                    WebApkIdentityResolver.isWebApkHostActivityClass(taskClsRaw)

                val pkg: String
                val topIsHostedStub: Boolean
                val topIsExplicitHostOwn: Boolean
                when {
                    WebApkIdentityResolver.isWebApkPackage(taskPkgRaw) -> {
                        pkg = taskPkgRaw
                        topIsHostedStub = false
                        topIsExplicitHostOwn = false
                    }
                    topPkgRaw != null &&
                        WebApkIdentityResolver.isWebApkPackage(topPkgRaw) &&
                        PackageTokenValidator.isValidPackageName(topPkgRaw) -> {
                        pkg = topPkgRaw
                        topIsHostedStub = false
                        topIsExplicitHostOwn = false
                    }
                    !HostedAppIdentityResolver.isHostOrStubTaskBaseEligible(taskPkgRaw) -> {
                        pkg = taskPkgRaw
                        topIsHostedStub = false
                        topIsExplicitHostOwn = false
                    }
                    topCompMatch != null &&
                        topPkgRaw != null &&
                        HostedAppIdentityResolver.isExplicitHostOwnActivityClass(topPkgRaw, topClsRaw) &&
                        PackageTokenValidator.isValidPackageName(topPkgRaw) -> {
                        pkg = topPkgRaw
                        topIsHostedStub = false
                        topIsExplicitHostOwn = true
                    }
                    else -> {
                        val stubCand = listOfNotNull(
                            topPkgRaw?.takeIf { HostedAppIdentityResolver.isKnownStubPackage(it) },
                            HostedAppIdentityResolver.resolveHostedStubFromComponent(topPkgRaw, topClsRaw),
                            taskPkgRaw.takeIf { HostedAppIdentityResolver.isKnownStubPackage(it) },
                            HostedAppIdentityResolver.resolveHostedStubFromComponent(taskPkgRaw, taskClsRaw),
                        ).firstOrNull { cand ->
                            PackageTokenValidator.isValidPackageName(cand) &&
                                isHostedStubInstalled(cand, taskUserId)
                        }
                        if (stubCand != null) {
                            pkg = stubCand
                            topIsHostedStub = true
                            topIsExplicitHostOwn = false
                        } else {
                            val topExplicitNullFallback = topCompMatch == null &&
                                HostedAppIdentityResolver.isExplicitHostOwnActivityClass(taskPkgRaw, taskClsRaw)
                            pkg = topPkgRaw?.takeIf {
                                !HostedAppIdentityResolver.isKnownStubPackage(it) &&
                                    PackageTokenValidator.isValidPackageName(it)
                            }
                                ?: HostedAppIdentityResolver.hostPackageForStub(taskPkgRaw)
                                ?: taskPkgRaw
                            topIsHostedStub = false
                            topIsExplicitHostOwn = topExplicitNullFallback
                        }
                    }
                }
                if (tid >= 0 && PackageTokenValidator.isValidPackageName(pkg) && seenTaskIds.add(tid)) {
                    val explicitVisible = VISIBLE_REGEX.find(trimmed)?.groupValues?.get(1)?.toBooleanStrictOrNull() ?: true
                    tasks += ObservedRunningTask(
                        taskId = tid,
                        packageName = pkg,
                        isVisible = explicitVisible,
                        hasLiveActivities = true,
                        userId = taskUserId,
                        topActivityIsWebApkHost = isWebApkHost,
                        topActivityIsHostedStub = topIsHostedStub,
                        topActivityIsExplicitHostOwn = topIsExplicitHostOwn,
                    )
                }
            }
            return tasks
        }
    }
}
