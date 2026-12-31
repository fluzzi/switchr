@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package com.switchr.app.privileged

import com.switchr.app.model.AppProfileKey
import com.switchr.app.model.HostedAppIdentityResolver
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.lang.reflect.InvocationTargetException
import java.nio.charset.StandardCharsets
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ShizukuControllerTest {

    @Rule
    @JvmField
    val tempFolder = TemporaryFolder()

    private class DeadObjectException(message: String = "dead_object") : Exception(message)
    private class RemoteException(message: String = "remote_exception") : Exception(message)
    private class BadParcelableException(message: String = "bad_parcelable") : RuntimeException(message)

    private class RecordingFallbackController : PrivilegedController {
        override val capabilityState: PrivilegedCapabilityState = PrivilegedCapabilityState.StandardOnly
        override val isForceCloseSupported: Boolean = false
        val launched = mutableListOf<Pair<String, Boolean>>()
        val closed = mutableListOf<Pair<String, Int?>>()
        var nextLaunchResult: (String, Boolean) -> LaunchAppResult = { _, _ ->
            LaunchAppResult.Launched(usedPrivilegedBypass = false)
        }

        override fun launchApp(packageName: String): LaunchAppResult {
            launched += packageName to false
            return nextLaunchResult(packageName, false)
        }

        override fun launchAppAdjacent(packageName: String): LaunchAppResult {
            launched += packageName to true
            return nextLaunchResult(packageName, true)
        }

        override fun queryRunningPackages(): Set<String> = emptySet()

        override fun closeApp(packageName: String, taskId: Int?): CloseAppResult {
            closed += packageName to taskId
            return CloseAppResult.UnsupportedInStandardMode(packageName)
        }
    }

    private class FakeGateway(
        var installed: Boolean = true,
        var binderAlive: Boolean = true,
        var permissionGranted: Boolean = true,
        var permissionRequestResult: Boolean = true,
        var componentResolver: (String) -> ResolvedComponentTarget? = { pkg ->
            ResolvedComponentTarget(packageName = pkg, activityClassName = "$pkg.MainActivity")
        },
        var pingError: Throwable? = null,
    ) : ShizukuRuntimeGateway {
        var installedCalls: Int = 0
        var pingCalls: Int = 0
        var permissionCheckCalls: Int = 0
        var requestPermissionCalls: Int = 0
        var resolveComponentCalls: Int = 0

        fun resetCounters() {
            installedCalls = 0
            pingCalls = 0
            permissionCheckCalls = 0
            requestPermissionCalls = 0
            resolveComponentCalls = 0
        }

        override fun isShizukuInstalled(): Boolean {
            installedCalls++
            return installed
        }

        override fun pingBinder(): Boolean {
            pingCalls++
            pingError?.let { throw it }
            return binderAlive
        }

        override fun isPermissionGranted(): Boolean {
            permissionCheckCalls++
            return permissionGranted
        }

        override fun requestPermission(requestCode: Int): Boolean {
            requestPermissionCalls++
            return permissionRequestResult
        }

        override fun resolveLaunchComponent(packageName: String): ResolvedComponentTarget? {
            resolveComponentCalls++
            return componentResolver(packageName)
        }
    }

    private class FakeBinderPort(
        var onStartActivity: (ResolvedComponentTarget, Boolean) -> Int = { _, _ -> 0 },
        var onGetRunningTasks: (Int) -> List<ObservedRunningTask> = { emptyList() },
        var onForceStop: (String) -> Boolean = { true },
        var onRemoveTask: (Int) -> Boolean = { true },
    ) : ShizukuBinderPort {
        val started = mutableListOf<Pair<ResolvedComponentTarget, Boolean>>()
        val runningQueries = mutableListOf<Int>()
        val forceStopped = mutableListOf<String>()
        val removedTasks = mutableListOf<Int>()

        override fun startActivityPrivileged(target: ResolvedComponentTarget, adjacent: Boolean): Int {
            started += target to adjacent
            return onStartActivity(target, adjacent)
        }

        override fun getRunningTasks(maxTasks: Int): List<ObservedRunningTask> {
            runningQueries += maxTasks
            return onGetRunningTasks(maxTasks)
        }

        override fun forceStopPackage(packageName: String): Boolean {
            forceStopped += packageName
            return onForceStop(packageName)
        }

        override fun removeTask(taskId: Int): Boolean {
            removedTasks += taskId
            return onRemoveTask(taskId)
        }
    }

    private class FakeShellPort(
        var handler: (List<String>, Long) -> ShellCommandResult = { _, _ -> ShellCommandResult(0, "") },
    ) : ShizukuShellPort {
        val commands = mutableListOf<Pair<List<String>, Long>>()

        override fun executeCommand(argv: List<String>, timeoutMs: Long): ShellCommandResult {
            commands += argv to timeoutMs
            return handler(argv, timeoutMs)
        }
    }

    @Test
    fun optInDefaultsOffAndUiGettersNeverTriggerGatewayIpc() {
        var nowMs = 1_000L
        val fallback = RecordingFallbackController()
        val gateway = FakeGateway(installed = true, binderAlive = true, permissionGranted = true)
        val binder = FakeBinderPort()
        val shell = FakeShellPort()
        val snapshots = mutableListOf<ShizukuDiagnosticsSnapshot>()

        val controller = ShizukuController(
            standardFallback = fallback,
            gateway = gateway,
            binderPort = binder,
            shellPort = shell,
            clock = PrivilegedClock { nowMs },
            homePackagesProvider = { setOf("com.teslacoilsw.launcher") },
            onDiagnosticsPublished = { snapshots += it },
        )

        // Default disabled: StandardOnly, zero IPC during UI-safe @Volatile reads
        gateway.resetCounters()
        assertEquals(PrivilegedCapabilityState.StandardOnly, controller.capabilityState)
        assertFalse(controller.isForceCloseSupported)
        assertFalse(controller.diagnosticsSnapshot.shizukuEnabled)
        assertTrue(controller.peekCachedRunningTasksSnapshot().runningPackages.isEmpty())
        assertTrue(controller.isRunningTasksCacheExpired())
        assertEquals(0, gateway.installedCalls)
        assertEquals(0, gateway.pingCalls)
        assertEquals(0, gateway.permissionCheckCalls)

        // Disabled mode routes cleanly to StandardController and rejects force-close/running-tasks safely
        assertEquals(LaunchAppResult.Launched(false), controller.launchApp("com.android.chrome"))
        assertEquals(listOf("com.android.chrome" to false), fallback.launched)
        assertEquals(
            CloseAppResult.UnsupportedInStandardMode("com.android.chrome"),
            controller.closeApp("com.android.chrome"),
        )
        assertTrue(controller.queryRunningPackages().isEmpty())
        assertTrue(binder.started.isEmpty())
        assertTrue(shell.commands.isEmpty())

        // Opt-in enabled transitions through permission states without IPC on getters
        gateway.installed = false
        assertEquals(PrivilegedCapabilityState.StandardOnly, controller.setOptInEnabled(true))
        assertEquals(ShizukuPermissionStatus.NOT_INSTALLED, controller.diagnosticsSnapshot.permissionStatus)

        gateway.installed = true
        gateway.binderAlive = false
        assertEquals(PrivilegedCapabilityState.StandardOnly, controller.refreshStatus())
        assertEquals(ShizukuPermissionStatus.BINDER_NOT_RUNNING, controller.diagnosticsSnapshot.permissionStatus)

        gateway.binderAlive = true
        gateway.permissionGranted = false
        assertEquals(PrivilegedCapabilityState.StandardOnly, controller.refreshStatus())
        assertEquals(ShizukuPermissionStatus.PERMISSION_REQUIRED, controller.diagnosticsSnapshot.permissionStatus)

        gateway.permissionGranted = true
        assertEquals(PrivilegedCapabilityState.ShizukuReady, controller.refreshStatus())
        assertEquals(ShizukuPermissionStatus.GRANTED, controller.diagnosticsSnapshot.permissionStatus)
        assertEquals(ShizukuBackendKind.BINDER, controller.diagnosticsSnapshot.activeBackend)

        gateway.resetCounters()
        assertTrue(controller.isForceCloseSupported)
        assertTrue(controller.capabilityState is PrivilegedCapabilityState.ShizukuReady)
        assertEquals(ShizukuPermissionStatus.GRANTED, controller.diagnosticsSnapshot.permissionStatus)
        assertTrue(controller.isRunningTasksCacheExpired())
        assertEquals(0, gateway.installedCalls)
        assertEquals(0, gateway.pingCalls)
        assertEquals(0, gateway.permissionCheckCalls)
    }

    @Test
    fun privileged4AFallsBackBinderToShellOnHiddenApiRestrictionsAndDegradesOnDeadOrSecurityErrors() {
        val fallback = RecordingFallbackController()
        val gateway = FakeGateway()
        val binder = FakeBinderPort()
        val shell = FakeShellPort()
        val controller = ShizukuController(
            standardFallback = fallback,
            gateway = gateway,
            binderPort = binder,
            shellPort = shell,
            clock = PrivilegedClock { 5_000L },
        )
        controller.setOptInEnabled(true)

        // 1. Binder 4A works cleanly for normal & adjacent launch
        assertEquals(LaunchAppResult.Launched(usedPrivilegedBypass = true), controller.launchApp("org.telegram.messenger"))
        assertEquals(LaunchAppResult.Launched(usedPrivilegedBypass = true), controller.launchAppAdjacent("com.android.chrome"))
        assertEquals(2, binder.started.size)
        assertFalse(binder.started[0].second)
        assertTrue(binder.started[1].second)
        assertTrue(fallback.launched.isEmpty())

        // 2. Hidden-API / LinkageError on Binder falls back to Level-2 pure-argv shell WITHOUT tripping Circuit Breaker
        binder.onStartActivity = { _, _ ->
            throw InvocationTargetException(ShizukuHiddenApiRestrictedException("startActivity hidden-api blocked"))
        }
        assertEquals(LaunchAppResult.Launched(usedPrivilegedBypass = true), controller.launchApp("com.spotify.music"))
        assertEquals(PrivilegedCapabilityState.ShizukuReady, controller.capabilityState)
        assertEquals(ShizukuBackendKind.SHELL_FALLBACK, controller.diagnosticsSnapshot.activeBackend)
        assertFalse(controller.diagnosticsSnapshot.isCircuitBreakerOpen)
        assertEquals(
            listOf(
                "cmd",
                "activity",
                "start-activity",
                "--user",
                "0",
                "-a",
                "android.intent.action.MAIN",
                "-c",
                "android.intent.category.LAUNCHER",
                "-f",
                ShizukuController.LAUNCH_FLAGS.toString(),
                "-n",
                "com.spotify.music/com.spotify.music.MainActivity",
            ),
            shell.commands.single().first,
        )

        // 3. Adjacent launch via shell uses ADJACENT_LAUNCH_FLAGS
        shell.commands.clear()
        binder.onStartActivity = { _, _ -> throw NoSuchMethodError("Android 17 signature drift") }
        assertEquals(LaunchAppResult.Launched(usedPrivilegedBypass = true), controller.launchAppAdjacent("com.google.android.keep"))
        assertTrue(shell.commands.single().first.contains(ShizukuController.ADJACENT_LAUNCH_FLAGS.toString()))

        // 4. DeadObjectException (wrapped in InvocationTargetException) opens Circuit Breaker immediately
        //    WITHOUT calling shellPort, and falls back to StandardController in the very same call.
        shell.commands.clear()
        binder.onStartActivity = { _, _ -> throw InvocationTargetException(DeadObjectException()) }
        val degradedRes = controller.launchApp("com.android.settings")
        assertEquals(LaunchAppResult.Launched(usedPrivilegedBypass = false), degradedRes)
        assertEquals(listOf("com.android.settings" to false), fallback.launched)
        assertTrue(shell.commands.isEmpty())
        assertTrue(controller.capabilityState is PrivilegedCapabilityState.Degraded)
        assertTrue(controller.diagnosticsSnapshot.isCircuitBreakerOpen)
        assertEquals(1, controller.diagnosticsSnapshot.circuitTripCount)
        assertFalse(controller.isForceCloseSupported)

        // 5. While Circuit Breaker is open, subsequent calls go directly to StandardController (0 binder/shell IPC)
        binder.started.clear()
        shell.commands.clear()
        gateway.resetCounters()
        assertEquals(LaunchAppResult.Launched(usedPrivilegedBypass = false), controller.launchApp("com.example.next"))
        assertTrue(binder.started.isEmpty())
        assertTrue(shell.commands.isEmpty())
        assertEquals(0, gateway.resolveComponentCalls)
    }

    @Test
    fun privileged4BCachesWith2SecondTtlFallsBackToShellAndClearsOnBinderDeadOrOptOut() {
        var nowMs = 10_000L
        val fallback = RecordingFallbackController()
        val gateway = FakeGateway()
        val binder = FakeBinderPort(
            onGetRunningTasks = {
                listOf(
                    ObservedRunningTask(taskId = 10, packageName = "com.switchr.app"),
                    ObservedRunningTask(taskId = 11, packageName = "com.android.systemui"),
                    ObservedRunningTask(taskId = 42, packageName = "org.telegram.messenger"),
                    ObservedRunningTask(taskId = 43, packageName = "com.android.chrome"),
                )
            },
        )
        val shell = FakeShellPort()
        val controller = ShizukuController(
            standardFallback = fallback,
            gateway = gateway,
            binderPort = binder,
            shellPort = shell,
            clock = PrivilegedClock { nowMs },
        )
        controller.setOptInEnabled(true)

        // 1. Cold query invokes Binder and filters switchr + systemui
        val snap1 = controller.queryRunningTasksSnapshot()
        assertEquals(setOf("org.telegram.messenger", "com.android.chrome"), snap1.runningPackages)
        assertEquals(mapOf("org.telegram.messenger" to 42, "com.android.chrome" to 43), snap1.taskIdsByPackage)
        assertEquals("org.telegram.messenger", snap1.topTaskPackage)
        assertEquals(1, binder.runningQueries.size)
        assertFalse(controller.isRunningTasksCacheExpired())

        // 2. Within 2,000 ms TTL, returns cached snapshot with 0 Binder calls
        nowMs += 1_999L
        assertFalse(controller.isRunningTasksCacheExpired())
        assertEquals(snap1, controller.queryRunningTasksSnapshot())
        assertEquals(1, binder.runningQueries.size)

        // 3. Past 2,000 ms TTL, falls back cleanly binder -> shell on IllegalAccessException / hidden-API block
        nowMs += 1L
        assertTrue(controller.isRunningTasksCacheExpired())
        binder.onGetRunningTasks = {
            throw InvocationTargetException(IllegalAccessException("hidden IActivityTaskManager.getTasks blocked"))
        }
        shell.handler = { argv, _ ->
            when (argv) {
                listOf("dumpsys", "activity", "recents") -> ShellCommandResult(
                    exitCode = 1,
                    stdout = "",
                    stderr = "recents disabled",
                )
                listOf("cmd", "activity", "stack", "list") -> ShellCommandResult(
                    exitCode = 0,
                    stdout = """
                        Task{abcd123 #99 visible=true type=standard A=10101:com.spotify.music U=0 StackGap}
                          * taskId=100: com.google.android.youtube/com.google.android.youtube.HomeActivity bounds=[0,0][1080,2400]
                    """.trimIndent(),
                )
                else -> error("Unexpected shell argv: $argv")
            }
        }
        val snap2 = controller.queryRunningTasksSnapshot()
        assertEquals(
            listOf(
                listOf("dumpsys", "activity", "recents"),
                listOf("cmd", "activity", "stack", "list"),
            ),
            shell.commands.map { it.first },
        )
        assertEquals(setOf("com.spotify.music", "com.google.android.youtube"), snap2.runningPackages)
        assertEquals(mapOf("com.spotify.music" to 99, "com.google.android.youtube" to 100), snap2.taskIdsByPackage)
        assertEquals(ShizukuBackendKind.SHELL_FALLBACK, controller.diagnosticsSnapshot.activeBackend)
        assertFalse(controller.diagnosticsSnapshot.isCircuitBreakerOpen)
        assertEquals(2, controller.diagnosticsSnapshot.cachedRunningAppCount)

        // 4. Disabling opt-in clears cached 4B snapshot immediately
        controller.setOptInEnabled(false)
        assertTrue(controller.peekCachedRunningTasksSnapshot().runningPackages.isEmpty())
        assertEquals(0, controller.diagnosticsSnapshot.cachedRunningAppCount)

        // 5. onBinderDead trips Circuit Breaker and clears cached 4B snapshot
        controller.setOptInEnabled(true)
        binder.onGetRunningTasks = { listOf(ObservedRunningTask(55, "org.signal.app")) }
        nowMs += 5_000L
        assertEquals(setOf("org.signal.app"), controller.queryRunningPackages())
        controller.onBinderDead()
        assertTrue(controller.peekCachedRunningTasksSnapshot().runningPackages.isEmpty())
        assertEquals(PrivilegedCapabilityState.Degraded("binder_dead"), controller.capabilityState)
    }

    @Test
    fun privileged4CEnforcesTokenAndProtectedPackageGuardsAndDegradesRemoveTaskCleanly() {
        var nowMs = 20_000L
        val fallback = RecordingFallbackController()
        val gateway = FakeGateway()
        val binder = FakeBinderPort(
            onGetRunningTasks = { listOf(ObservedRunningTask(taskId = 77, packageName = "org.telegram.messenger")) },
        )
        val shell = FakeShellPort()
        val homePkg = "com.teslacoilsw.launcher"
        val controller = ShizukuController(
            standardFallback = fallback,
            gateway = gateway,
            binderPort = binder,
            shellPort = shell,
            clock = PrivilegedClock { nowMs },
            homePackagesProvider = { setOf(homePkg) },
        )
        controller.setOptInEnabled(true)
        controller.queryRunningTasksSnapshot()

        // 1. Counterexamples: injection strings and protected packages rejected with 0 IPC/shell
        val injectionInputs = listOf(
            "   ",
            "; rm -rf /",
            "--user 99",
            "-f",
            "com.bad\ncom.evil",
            "com.bad package",
            "123.invalid.pkg",
            "singleword",
        )
        for (bad in injectionInputs) {
            val res = controller.closeApp(bad)
            assertTrue("Expected FailedSafe for '$bad', got $res", res is CloseAppResult.FailedSafe)
        }
        val protectedPkgs = listOf(
            "com.switchr.app",
            "com.android.systemui",
            "android",
            "moe.shizuku.privileged.api",
            homePkg,
        )
        for (prot in protectedPkgs) {
            assertEquals(CloseAppResult.FailedSafe(prot, "protected_package"), controller.closeApp(prot))
        }
        assertTrue(binder.forceStopped.isEmpty())
        assertTrue(shell.commands.isEmpty())

        // 2. Happy path 4C resolves taskId from 4B cache, runs forceStop + removeTask, invalidates 4B cache
        val closed = controller.closeApp("org.telegram.messenger")
        assertEquals(CloseAppResult.Closed(removedFromRecents = true), closed)
        assertEquals(listOf("org.telegram.messenger"), binder.forceStopped)
        assertEquals(listOf(77), binder.removedTasks)
        assertTrue(controller.peekCachedRunningTasksSnapshot().runningPackages.isEmpty())
        assertTrue(controller.isRunningTasksCacheExpired())

        // 3. forceStop succeeds via Shell fallback after hidden-API error, removeTask unsupported on API 37 ->
        //    marks removeTaskSupported = false and returns Closed(removedFromRecents = false) WITHOUT tripping Circuit Breaker
        binder.onForceStop = { throw ShizukuHiddenApiRestrictedException("forceStopPackage hidden-api blocked") }
        binder.onRemoveTask = { throw NoSuchMethodError("removeTask removed in Android 17") }
        shell.handler = { argv, _ ->
            if (argv.take(3) == listOf("cmd", "activity", "force-stop")) {
                ShellCommandResult(exitCode = 0, stdout = "")
            } else {
                ShellCommandResult(exitCode = 1, stdout = "", stderr = "Unknown command: stack remove")
            }
        }
        val partialClosed = controller.closeApp("com.android.chrome", taskId = 88)
        assertEquals(CloseAppResult.Closed(removedFromRecents = false), partialClosed)
        assertEquals(PrivilegedCapabilityState.ShizukuReady, controller.capabilityState)
        assertFalse(controller.diagnosticsSnapshot.removeTaskSupported)
        assertFalse(controller.diagnosticsSnapshot.isCircuitBreakerOpen)
        assertEquals(
            listOf("cmd", "activity", "force-stop", "--user", "0", "com.android.chrome"),
            shell.commands.first().first,
        )

        // 4. Subsequent closeApp does not retry unsupported removeTask, and SecurityException trips Circuit Breaker
        binder.removedTasks.clear()
        shell.commands.clear()
        assertEquals(CloseAppResult.Closed(removedFromRecents = false), controller.closeApp("com.spotify.music", taskId = 90))
        assertTrue(binder.removedTasks.isEmpty())

        binder.onForceStop = { throw InvocationTargetException(SecurityException("shizuku permission revoked")) }
        val healthySecFail = controller.closeApp("com.google.android.keep")
        assertTrue(healthySecFail is CloseAppResult.FailedSafe)
        assertFalse(controller.diagnosticsSnapshot.isCircuitBreakerOpen)
        assertEquals(PrivilegedCapabilityState.ShizukuReady, controller.capabilityState)

        gateway.permissionGranted = false
        val secFail = controller.closeApp("com.google.android.keep")
        assertTrue(secFail is CloseAppResult.FailedSafe)
        assertTrue(controller.diagnosticsSnapshot.isCircuitBreakerOpen)
    }

    @Test
    fun circuitBreakerTripsOnGatewayLinkageErrorAndRecoversOnBinderPermissionOrReset() {
        val gateway = FakeGateway()
        val controller = ShizukuController(
            standardFallback = RecordingFallbackController(),
            gateway = gateway,
            binderPort = FakeBinderPort(),
            shellPort = FakeShellPort(),
        )
        gateway.pingError = NoSuchMethodError("Shizuku.pingBinder changed")
        val afterTrip = controller.setOptInEnabled(true)
        assertTrue(afterTrip is PrivilegedCapabilityState.Degraded)
        assertTrue(controller.diagnosticsSnapshot.isCircuitBreakerOpen)
        assertEquals(1, controller.diagnosticsSnapshot.circuitTripCount)

        // Fix error: open breaker stays open on refreshStatus until explicit reset / binderReceived / permission granted
        gateway.pingError = null
        gateway.resetCounters()
        assertTrue(controller.refreshStatus() is PrivilegedCapabilityState.Degraded)
        assertEquals(0, gateway.pingCalls)

        // onBinderReceived auto-recovers when Shizuku is alive & granted
        assertEquals(PrivilegedCapabilityState.ShizukuReady, controller.onBinderReceived())
        assertFalse(controller.diagnosticsSnapshot.isCircuitBreakerOpen)

        // Trip via RemoteException wrapper then recover via resetCircuitBreakerAndProbe
        val ctl2 = ShizukuController(
            standardFallback = RecordingFallbackController(),
            gateway = FakeGateway(),
            binderPort = FakeBinderPort(onStartActivity = { _, _ -> throw RemoteException("binder transaction failed") }),
            shellPort = null, // No shell port -> forces trip
        )
        ctl2.setOptInEnabled(true)
        ctl2.launchApp("com.android.chrome")
        assertTrue(ctl2.diagnosticsSnapshot.isCircuitBreakerOpen)
        assertEquals(PrivilegedCapabilityState.ShizukuReady, ctl2.resetCircuitBreakerAndProbe())
        assertFalse(ctl2.diagnosticsSnapshot.isCircuitBreakerOpen)

        // Permission revoked clears ShizukuReady cleanly
        assertEquals(PrivilegedCapabilityState.StandardOnly, ctl2.onPermissionResult(granted = false))
        assertEquals(ShizukuPermissionStatus.PERMISSION_REQUIRED, ctl2.diagnosticsSnapshot.permissionStatus)
        assertEquals(PrivilegedCapabilityState.ShizukuReady, ctl2.onPermissionResult(granted = true))
    }

    @Test
    fun privilegedConfigRepositoryHydratesPersistsAndRollsBackAtomicallyOnIoException() = runTest {
        val testDispatcher = StandardTestDispatcher(testScheduler)
        val dsFile = tempFolder.newFile("priv_prefs.preferences_pb").apply { delete() }
        val dataStore = createFileBackedPrivilegedDataStore(file = dsFile, scope = backgroundScope)
        val realPersistence = DataStorePrivilegedConfigPersistence(dataStore)
        val controller = ShizukuController(
            standardFallback = RecordingFallbackController(),
            gateway = FakeGateway(),
            binderPort = FakeBinderPort(),
        )
        val repo = PrivilegedConfigRepository(
            persistence = realPersistence,
            ioDispatcher = testDispatcher,
            onConfigApplied = { cfg -> controller.setOptInEnabled(cfg.shizukuEnabled) },
            onPersistenceHealthChanged = { hydrated, degraded ->
                controller.updatePersistenceHealth(hydrated, degraded)
            },
        )

        // 1. Default off
        assertEquals(PrivilegedConfig(shizukuEnabled = false), repo.hydrate())
        assertTrue(controller.diagnosticsSnapshot.isHydrated)
        assertFalse(controller.diagnosticsSnapshot.isPersistenceDegraded)
        assertEquals(PrivilegedCapabilityState.StandardOnly, controller.capabilityState)

        // 2. Opt-in commits to DataStore & enables controller
        assertEquals(PrivilegedConfigMutationResult.Committed, repo.setShizukuEnabled(true))
        assertTrue(repo.state.value.shizukuEnabled)
        assertTrue(realPersistence.readConfig().shizukuEnabled)
        assertEquals(PrivilegedCapabilityState.ShizukuReady, controller.capabilityState)

        // 3. Re-hydrating new instance reads persisted true
        val repoReloaded = PrivilegedConfigRepository(
            persistence = realPersistence,
            ioDispatcher = testDispatcher,
        )
        assertEquals(PrivilegedConfig(shizukuEnabled = true), repoReloaded.hydrate())

        // 4. Counterexamples: read failure & write IOException keep disk/memory intact
        var diskValue = PrivilegedConfig(shizukuEnabled = false)
        var failRead = true
        var failWrite = false
        val failingStore = object : PrivilegedConfigPersistenceStore {
            override suspend fun readConfig(): PrivilegedConfig {
                if (failRead) throw IOException("corrupt_disk")
                return diskValue
            }

            override suspend fun writeConfig(config: PrivilegedConfig) {
                if (failWrite) throw IOException("read_only_fs")
                diskValue = config
            }
        }
        val failingController = ShizukuController(
            standardFallback = RecordingFallbackController(),
            gateway = FakeGateway(),
            binderPort = FakeBinderPort(),
        )
        val failingRepo = PrivilegedConfigRepository(
            persistence = failingStore,
            ioDispatcher = testDispatcher,
            onConfigApplied = { cfg -> failingController.setOptInEnabled(cfg.shizukuEnabled) },
            onPersistenceHealthChanged = { hydrated, degraded ->
                failingController.updatePersistenceHealth(hydrated, degraded)
            },
        )
        val readFailRes = failingRepo.setShizukuEnabled(true)
        assertTrue(readFailRes is PrivilegedConfigMutationResult.PersistenceFailed)
        assertFalse(failingRepo.state.value.shizukuEnabled)
        assertTrue(failingController.diagnosticsSnapshot.isPersistenceDegraded)
        assertFalse(failingController.capabilityState is PrivilegedCapabilityState.ShizukuReady)

        // Recover hydration, then fail writeConfig -> rolls back memory + disk + controller
        failRead = false
        failWrite = true
        assertEquals(PrivilegedConfig(shizukuEnabled = false), failingRepo.hydrate())
        val writeFailRes = failingRepo.setShizukuEnabled(true)
        assertTrue(writeFailRes is PrivilegedConfigMutationResult.PersistenceFailed)
        assertFalse(failingRepo.state.value.shizukuEnabled)
        assertFalse(diskValue.shizukuEnabled)
        assertEquals(PrivilegedCapabilityState.StandardOnly, failingController.capabilityState)
    }

    @Test
    fun shizukuProcessRunnerSucceedsWithoutCallingBaseWaitForTimeoutOrIsAliveAndDrainsLargeOutput() {
        val largePayload = "A".repeat(24_576)
        val pipedIn = PipedInputStream(1024)
        val pipedOut = PipedOutputStream(pipedIn)
        val errBytes = ByteArrayInputStream("minor stderr".toByteArray(StandardCharsets.UTF_8))
        val outClosed = AtomicBoolean(false)
        val inClosed = AtomicBoolean(false)
        val errClosed = AtomicBoolean(false)
        val exited = AtomicBoolean(false)
        val exitLatch = CountDownLatch(1)

        val wrappedIn = object : InputStream() {
            override fun read(): Int = pipedIn.read()
            override fun read(b: ByteArray, off: Int, len: Int): Int = pipedIn.read(b, off, len)
            override fun close() {
                inClosed.set(true)
                pipedIn.close()
            }
        }
        val wrappedErr = object : InputStream() {
            override fun read(): Int = errBytes.read()
            override fun read(b: ByteArray, off: Int, len: Int): Int = errBytes.read(b, off, len)
            override fun close() {
                errClosed.set(true)
                errBytes.close()
            }
        }
        val trackedOut = object : OutputStream() {
            override fun write(b: Int) = Unit
            override fun close() {
                outClosed.set(true)
            }
        }

        val fakeProcess = object : java.lang.Process() {
            override fun getOutputStream(): OutputStream = trackedOut
            override fun getInputStream(): InputStream = wrappedIn
            override fun getErrorStream(): InputStream = wrappedErr
            override fun waitFor(): Int {
                exitLatch.await(3, TimeUnit.SECONDS)
                return 0
            }
            override fun exitValue(): Int {
                if (!exited.get()) {
                    // Simulates rikka.shizuku.ShizukuRemoteProcess.exitValue() over Binder
                    throw IllegalArgumentException("process hasn't exited")
                }
                return 0
            }
            override fun destroy() = Unit
            override fun waitFor(timeout: Long, unit: TimeUnit): Boolean =
                throw AssertionError("Process.waitFor(long, TimeUnit) must NEVER be called")
            override fun isAlive(): Boolean =
                throw AssertionError("Process.isAlive() must NEVER be called")
        }

        val writerThread = Thread {
            pipedOut.write(largePayload.toByteArray(StandardCharsets.UTF_8))
            pipedOut.flush()
            pipedOut.close()
            exited.set(true)
            exitLatch.countDown()
        }.apply {
            isDaemon = true
            start()
        }

        val result = ShizukuProcessRunner.executeManagedProcess(fakeProcess, timeoutMs = 2_000L)
        writerThread.join(2_000L)

        assertFalse(result.timedOut)
        assertEquals(0, result.exitCode)
        assertEquals(largePayload, result.stdout)
        assertEquals("minor stderr", result.stderr)
        assertTrue(outClosed.get())
        assertTrue(inClosed.get())
        assertTrue(errClosed.get())

        // Overflow > 65_536 chars still drains to EOF without pipe deadlock and truncates cleanly
        val overflowPayload = "B".repeat(72_000)
        val overflowIn = PipedInputStream(1024)
        val overflowOut = PipedOutputStream(overflowIn)
        val overflowExited = AtomicBoolean(false)
        val overflowLatch = CountDownLatch(1)
        val overflowProcess = object : java.lang.Process() {
            override fun getOutputStream(): OutputStream = ByteArrayOutputStream()
            override fun getInputStream(): InputStream = overflowIn
            override fun getErrorStream(): InputStream = ByteArrayInputStream(ByteArray(0))
            override fun waitFor(): Int {
                overflowLatch.await(3, TimeUnit.SECONDS)
                return 0
            }
            override fun exitValue(): Int {
                if (!overflowExited.get()) throw IllegalArgumentException("process hasn't exited")
                return 0
            }
            override fun destroy() = Unit
            override fun waitFor(timeout: Long, unit: TimeUnit): Boolean =
                throw AssertionError("Process.waitFor(long, TimeUnit) must NEVER be called")
            override fun isAlive(): Boolean =
                throw AssertionError("Process.isAlive() must NEVER be called")
        }
        val overflowWriter = Thread {
            overflowOut.write(overflowPayload.toByteArray(StandardCharsets.UTF_8))
            overflowOut.flush()
            overflowOut.close()
            overflowExited.set(true)
            overflowLatch.countDown()
        }.apply {
            isDaemon = true
            start()
        }

        val overflowRes = ShizukuProcessRunner.executeManagedProcess(overflowProcess, timeoutMs = 2_000L)
        overflowWriter.join(2_000L)
        assertFalse(overflowWriter.isAlive)
        assertFalse(overflowRes.timedOut)
        assertEquals(0, overflowRes.exitCode)
        assertEquals(ShizukuProcessRunner.MAX_SHELL_OUTPUT_CHARS, overflowRes.stdout.length)
    }

    @Test
    fun shizukuProcessRunnerHandlesTimeoutAndHostileFinallyWithoutThrowing() {
        val pipedIn = PipedInputStream(1024)
        val pipedOut = PipedOutputStream(pipedIn)
        val destroyCount = AtomicInteger(0)
        val destroyLatch = CountDownLatch(1)

        val hungProcess = object : java.lang.Process() {
            override fun getOutputStream(): OutputStream = ByteArrayOutputStream()
            override fun getInputStream(): InputStream = pipedIn
            override fun getErrorStream(): InputStream = ByteArrayInputStream(ByteArray(0))
            override fun waitFor(): Int {
                destroyLatch.await(3, TimeUnit.SECONDS)
                return 137
            }
            override fun exitValue(): Int {
                // Keeps throwing IllegalArgumentException even after destroy to exercise finally path
                throw IllegalArgumentException("process hasn't exited")
            }
            override fun destroy() {
                destroyCount.incrementAndGet()
                runCatching { pipedOut.close() }
                destroyLatch.countDown()
            }
            override fun destroyForcibly(): java.lang.Process {
                destroy()
                return this
            }
            override fun waitFor(timeout: Long, unit: TimeUnit): Boolean =
                throw AssertionError("Process.waitFor(long, TimeUnit) must NEVER be called")
            override fun isAlive(): Boolean =
                throw AssertionError("Process.isAlive() must NEVER be called")
        }

        val timedOutRes = ShizukuProcessRunner.executeManagedProcess(hungProcess, timeoutMs = 60L)
        assertTrue(timedOutRes.timedOut)
        assertEquals(-1, timedOutRes.exitCode)
        assertTrue(destroyCount.get() >= 1)

        // Counterexample: hostile streams & destroyForcibly throwing in finally must never propagate
        val hostileDestroyLatch = CountDownLatch(1)
        val hostileProcess = object : java.lang.Process() {
            private fun throwingStream(): InputStream = object : InputStream() {
                override fun read(): Int = -1
                override fun close() = throw IOException("close_failed")
            }
            override fun getOutputStream(): OutputStream = object : OutputStream() {
                override fun write(b: Int) = Unit
                override fun close() = throw IOException("stdin_close_failed")
            }
            override fun getInputStream(): InputStream = throwingStream()
            override fun getErrorStream(): InputStream = throwingStream()
            override fun waitFor(): Int {
                hostileDestroyLatch.await(2, TimeUnit.SECONDS)
                return -1
            }
            override fun exitValue(): Int = throw IllegalArgumentException("process hasn't exited")
            override fun destroy() {
                hostileDestroyLatch.countDown()
                throw IllegalStateException("destroy_failed")
            }
            override fun destroyForcibly(): java.lang.Process {
                hostileDestroyLatch.countDown()
                throw IllegalStateException("destroy_forcibly_failed")
            }
        }
        val hostileRes = ShizukuProcessRunner.executeManagedProcess(hostileProcess, timeoutMs = 50L)
        assertTrue(hostileRes.timedOut)
        assertEquals(-1, hostileRes.exitCode)
    }

    @Test
    fun parseShellStackListAndBuildSnapshotHandlesAndroid15To17DumpsysRecents() {
        val recentsDump = """
            ACTIVITY MANAGER RECENT TASKS (dumpsys activity recents)
              Recent tasks:
              * Recent #0: Task{a1b2c3d #101 type=standard A=10162:org.telegram.messenger U=0 visible=true sz=1}
              * Recent #1: Task{b2c3d4e #102 type=standard A=com.android.chrome U=0 visible=false sz=2}
              * Recent #2: Task{c3d4e5f #103 type=standard A=10200:custom_affinity I=com.spotify.music/.MainActivity sz=1}
              * Recent #3: Task{d4e5f6a #104 type=standard A=10205:com.google.android.keep U=0 sz=0}
              * Recent #4: Task{e5f6a7b #105 type=standard A=10000:com.switchr.app U=0 sz=1}
              * Recent #5: Task{f6a7b8c #106 type=standard A=1000:com.android.systemui U=0 sz=1}
              * Recent #6: Task{0001112 #107 type=standard A=10210:com.evil;rm I=com.bad!/.Main sz=1}
              * Recent #7: Task{1112223 #108 type=standard A=10211:com.example.dual U=0 sz=0}
              * Recent #8: Task{2223334 #109 type=standard A=10211:com.example.dual U=0 sz=1}

              Visible recent tasks (most recent first):
              * Task{d4e5f6a #104 type=standard A=10205:com.google.android.keep U=0 sz=0}
              * Task{a1b2c3d #101 type=standard A=10162:org.telegram.messenger U=0 visible=true sz=1}
        """.trimIndent()

        val parsed = ShizukuController.parseShellStackList(recentsDump)
        assertEquals(
            listOf(
                ObservedRunningTask(101, "org.telegram.messenger", isVisible = true, hasLiveActivities = true),
                ObservedRunningTask(102, "com.android.chrome", isVisible = false, hasLiveActivities = true),
                ObservedRunningTask(103, "com.spotify.music", isVisible = true, hasLiveActivities = true),
                ObservedRunningTask(104, "com.google.android.keep", isVisible = false, hasLiveActivities = false),
                ObservedRunningTask(105, "com.switchr.app", isVisible = true, hasLiveActivities = true),
                ObservedRunningTask(106, "com.android.systemui", isVisible = true, hasLiveActivities = true),
                ObservedRunningTask(108, "com.example.dual", isVisible = false, hasLiveActivities = false),
                ObservedRunningTask(109, "com.example.dual", isVisible = true, hasLiveActivities = true),
            ),
            parsed,
        )

        val binder = FakeBinderPort(
            onGetRunningTasks = { throw ShizukuHiddenApiRestrictedException("getTasks blocked on API 37") },
        )
        val shell = FakeShellPort { argv, _ ->
            assertEquals(listOf("dumpsys", "activity", "recents"), argv)
            ShellCommandResult(exitCode = 0, stdout = recentsDump)
        }
        val controller = ShizukuController(
            standardFallback = RecordingFallbackController(),
            gateway = FakeGateway(),
            binderPort = binder,
            shellPort = shell,
            clock = PrivilegedClock { 4_000L },
        )
        controller.setOptInEnabled(true)

        val snap = controller.queryRunningTasksSnapshot()
        assertEquals(1, shell.commands.size)
        assertEquals("org.telegram.messenger", snap.topTaskPackage)
        assertEquals(
            setOf("org.telegram.messenger", "com.android.chrome", "com.spotify.music", "com.example.dual"),
            snap.runningPackages,
        )
        assertFalse("com.google.android.keep" in snap.runningPackages)
        assertFalse("com.switchr.app" in snap.runningPackages)
        assertFalse("com.android.systemui" in snap.runningPackages)
        assertEquals(104, snap.taskIdsByPackage["com.google.android.keep"])
        assertEquals(109, snap.taskIdsByPackage["com.example.dual"])
        assertEquals(101, snap.taskIdsByPackage["org.telegram.messenger"])
    }

    @Test
    fun privileged4BNonFatalShellFailuresDoNotTripCircuitBreakerAndSkipSecondaryOnTimeout() {
        var nowMs = 1_000L
        val binder = FakeBinderPort(
            onGetRunningTasks = { throw ShizukuHiddenApiRestrictedException("hidden getTasks") },
        )
        val shell = FakeShellPort { argv, _ ->
            when (argv) {
                listOf("dumpsys", "activity", "recents") -> ShellCommandResult(exitCode = 1, stdout = "", stderr = "error")
                listOf("cmd", "activity", "stack", "list") -> ShellCommandResult(exitCode = 127, stdout = "", stderr = "unknown")
                else -> error("Unexpected argv $argv")
            }
        }
        val controller = ShizukuController(
            standardFallback = RecordingFallbackController(),
            gateway = FakeGateway(),
            binderPort = binder,
            shellPort = shell,
            clock = PrivilegedClock { nowMs },
        )
        controller.setOptInEnabled(true)

        // 1. Both commands fail non-fatally -> empty snapshot, Circuit Breaker remains closed, 4A still works
        val snap1 = controller.queryRunningTasksSnapshot()
        assertTrue(snap1.runningPackages.isEmpty())
        assertEquals(PrivilegedCapabilityState.ShizukuReady, controller.capabilityState)
        assertTrue(controller.isForceCloseSupported)
        assertFalse(controller.diagnosticsSnapshot.isCircuitBreakerOpen)
        assertEquals(LaunchAppResult.Launched(usedPrivilegedBypass = true), controller.launchApp("com.android.chrome"))

        // 2. Primary command times out -> MUST NOT invoke secondary command, still non-fatal for 4B
        shell.commands.clear()
        shell.handler = { _, _ -> ShellCommandResult(exitCode = -1, stdout = "", timedOut = true) }
        val snap2 = controller.queryRunningTasksSnapshot()
        assertTrue(snap2.runningPackages.isEmpty())
        assertEquals(listOf(listOf("dumpsys", "activity", "recents")), shell.commands.map { it.first })
        assertEquals(PrivilegedCapabilityState.ShizukuReady, controller.capabilityState)
        assertTrue(controller.isForceCloseSupported)

        // 3. Non-fatal exception from shellPort does not trip breaker
        shell.handler = { _, _ -> throw ShizukuRemoteExecutionException("transient stream error") }
        val snap3 = controller.queryRunningTasksSnapshot()
        assertTrue(snap3.runningPackages.isEmpty())
        assertEquals(PrivilegedCapabilityState.ShizukuReady, controller.capabilityState)

        // After 3 consecutive non-fatal 4B failures, RUNNING_TASKS enters local backoff until cooldown expires
        shell.commands.clear()
        assertTrue(controller.queryRunningTasksSnapshot().runningPackages.isEmpty())
        assertTrue(shell.commands.isEmpty())

        // 4. Post-cooldown, primary exitCode=0 blank stdout + secondary failure commits empty TTL cache to avoid polling loop
        nowMs += ShizukuController.DEFAULT_OP_BACKOFF_COOLDOWN_MS
        shell.commands.clear()
        shell.handler = { argv, _ ->
            if (argv.first() == "dumpsys") {
                ShellCommandResult(exitCode = 0, stdout = "   ")
            } else {
                ShellCommandResult(exitCode = 1, stdout = "")
            }
        }
        val snap4 = controller.queryRunningTasksSnapshot()
        assertTrue(snap4.runningPackages.isEmpty())
        assertFalse(controller.isRunningTasksCacheExpired())
        shell.commands.clear()
        nowMs += 500L
        controller.queryRunningTasksSnapshot()
        assertTrue(shell.commands.isEmpty())
    }

    @Test
    fun privileged4BFatalShellExceptionTripsCircuitBreaker() {
        val binder = FakeBinderPort(
            onGetRunningTasks = { throw ShizukuHiddenApiRestrictedException("hidden getTasks") },
        )
        val shell = FakeShellPort { _, _ -> throw SecurityException("shizuku permission denied") }
        val gateway = FakeGateway()
        val controller = ShizukuController(
            standardFallback = RecordingFallbackController(),
            gateway = gateway,
            binderPort = binder,
            shellPort = shell,
        )
        controller.setOptInEnabled(true)

        // With gateway still healthy, SecurityException degrades only this call without tripping global breaker
        val healthySnap = controller.queryRunningTasksSnapshot()
        assertFalse(healthySnap.isAuthoritative)
        assertTrue(healthySnap.runningPackages.isEmpty())
        assertEquals(PrivilegedCapabilityState.ShizukuReady, controller.capabilityState)
        assertFalse(controller.diagnosticsSnapshot.isCircuitBreakerOpen)

        // When gateway confirms permission revoked, breaker trips immediately
        gateway.permissionGranted = false
        val snap = controller.queryRunningTasksSnapshot()
        assertFalse(snap.isAuthoritative)
        assertTrue(snap.runningPackages.isEmpty())
        assertTrue(controller.capabilityState is PrivilegedCapabilityState.Degraded)
        assertTrue(controller.diagnosticsSnapshot.isCircuitBreakerOpen)
        assertFalse(controller.isForceCloseSupported)

        val ctlDead = ShizukuController(
            standardFallback = RecordingFallbackController(),
            gateway = FakeGateway(),
            binderPort = binder,
            shellPort = FakeShellPort { _, _ -> throw DeadObjectException("binder died during shell") },
        )
        ctlDead.setOptInEnabled(true)
        assertTrue(ctlDead.queryRunningTasksSnapshot().runningPackages.isEmpty())
        assertTrue(ctlDead.capabilityState is PrivilegedCapabilityState.Degraded)
        assertTrue(ctlDead.diagnosticsSnapshot.isCircuitBreakerOpen)
    }

    @Test
    fun privileged4AShellInspectsStdoutErrorsWithoutTrippingGlobalBreakerUnlessSecurityException() {
        assertTrue(ShizukuController.containsShellError("Error: Activity class {com.foo/.Missing} does not exist.", ""))
        assertTrue(ShizukuController.containsShellError("Error type 3", ""))
        assertTrue(ShizukuController.containsShellError("", "Exception: failed"))
        assertTrue(ShizukuController.containsShellError("java.lang.SecurityException: denied", ""))
        assertFalse(
            ShizukuController.containsShellError(
                "Warning: Activity not started, intent has been delivered to currently running top-most instance.",
                "",
            ),
        )
        assertFalse(
            ShizukuController.containsShellError(
                "Starting: Intent { cmp=com.example.ErrorActivity/.Main }",
                "",
            ),
        )

        val fallback = RecordingFallbackController()
        val gateway = FakeGateway()
        val binder = FakeBinderPort(
            onStartActivity = { _, _ -> throw ShizukuHiddenApiRestrictedException("hidden startActivity") },
        )
        val shell = FakeShellPort()
        val controller = ShizukuController(
            standardFallback = fallback,
            gateway = gateway,
            binderPort = binder,
            shellPort = shell,
        )
        controller.setOptInEnabled(true)

        // 1. Per-app activity error on exitCode=0 delegates to StandardController WITHOUT tripping Circuit Breaker
        shell.handler = { _, _ ->
            ShellCommandResult(
                exitCode = 0,
                stdout = "Starting: Intent { cmp=com.foo/.Missing }\nError: Activity class {com.foo/.Missing} does not exist.",
            )
        }
        val missingRes = controller.launchApp("com.foo.missing")
        assertEquals(LaunchAppResult.Launched(usedPrivilegedBypass = false), missingRes)
        assertEquals(listOf("com.foo.missing" to false), fallback.launched)
        assertEquals(PrivilegedCapabilityState.ShizukuReady, controller.capabilityState)
        assertFalse(controller.diagnosticsSnapshot.isCircuitBreakerOpen)

        // 2. Warning ("delivered to top-most instance") with exitCode=0 counts as privileged success
        shell.handler = { _, _ ->
            ShellCommandResult(
                exitCode = 0,
                stdout = "Warning: Activity not started, intent has been delivered to currently running top-most instance.",
            )
        }
        val warnRes = controller.launchApp("com.spotify.music")
        assertEquals(LaunchAppResult.Launched(usedPrivilegedBypass = true), warnRes)
        assertEquals(ShizukuBackendKind.SHELL_FALLBACK, controller.diagnosticsSnapshot.activeBackend)

        // 3. SecurityException in stdout/stderr keeps breaker closed while gateway is healthy,
        //    and trips breaker once gateway confirms permission/binder loss.
        shell.handler = { _, _ ->
            ShellCommandResult(exitCode = 0, stdout = "java.lang.SecurityException: Permission Denial")
        }
        val healthySecRes = controller.launchApp("com.android.settings")
        assertEquals(LaunchAppResult.Launched(usedPrivilegedBypass = false), healthySecRes)
        assertEquals(PrivilegedCapabilityState.ShizukuReady, controller.capabilityState)
        assertFalse(controller.diagnosticsSnapshot.isCircuitBreakerOpen)

        gateway.permissionGranted = false
        val secRes = controller.launchApp("com.android.settings")
        assertEquals(LaunchAppResult.Launched(usedPrivilegedBypass = false), secRes)
        assertTrue(controller.capabilityState is PrivilegedCapabilityState.Degraded)
        assertTrue(controller.diagnosticsSnapshot.isCircuitBreakerOpen)
    }

    @Test
    fun android17BinderDriftExceptionsTriggerCleanShellFallbackAcross4A4B4C() {
        val driftExceptions: List<() -> Throwable> = listOf(
            { IllegalArgumentException("Parcel.readException argument mismatch") },
            { UnsupportedOperationException("API 37 unsupported Binder op") },
            { BadParcelableException("Parcelable mismatch") },
            { InvocationTargetException(BadParcelableException("wrapped parcelable mismatch")) },
        )

        for (errorFactory in driftExceptions) {
            val nowMs = 1_000L
            val binder = FakeBinderPort(
                onStartActivity = { _, _ -> throw errorFactory() },
                onGetRunningTasks = { throw errorFactory() },
                onForceStop = { throw errorFactory() },
                onRemoveTask = { throw errorFactory() },
            )
            val shell = FakeShellPort { argv, _ ->
                when (argv.first()) {
                    "dumpsys" -> ShellCommandResult(
                        exitCode = 0,
                        stdout = "Task{abc #77 A=10101:org.telegram.messenger sz=1}",
                    )
                    "cmd" -> ShellCommandResult(exitCode = 0, stdout = "")
                    else -> ShellCommandResult(exitCode = 1, stdout = "")
                }
            }
            val controller = ShizukuController(
                standardFallback = RecordingFallbackController(),
                gateway = FakeGateway(),
                binderPort = binder,
                shellPort = shell,
                clock = PrivilegedClock { nowMs },
            )
            controller.setOptInEnabled(true)

            assertEquals(LaunchAppResult.Launched(usedPrivilegedBypass = true), controller.launchApp("com.android.chrome"))
            assertEquals(ShizukuBackendKind.SHELL_FALLBACK, controller.diagnosticsSnapshot.activeBackend)
            assertFalse(controller.diagnosticsSnapshot.isCircuitBreakerOpen)

            val snap = controller.queryRunningTasksSnapshot()
            assertEquals(setOf("org.telegram.messenger"), snap.runningPackages)
            assertFalse(controller.diagnosticsSnapshot.isCircuitBreakerOpen)

            assertEquals(
                CloseAppResult.Closed(removedFromRecents = true),
                controller.closeApp("org.telegram.messenger", taskId = 77),
            )
            assertEquals(PrivilegedCapabilityState.ShizukuReady, controller.capabilityState)
            assertFalse(controller.diagnosticsSnapshot.isCircuitBreakerOpen)
        }
    }

    @Test
    fun privileged4DReturnsStandardUnsupportedAndExecutesZeroShellInStandardOrNonReadyModes() {
        val standardController = StandardController(
            object : AppLaunchStrategy {
                override fun resolveLaunchTarget(packageName: String): Any? = null
                override fun startResolvedTarget(target: Any, flags: Int) = Unit
            },
        )
        assertEquals(SystemBackGestureState(), standardController.querySystemBackGestureState())
        assertEquals(
            SystemBackMutationResult.UnsupportedInStandardMode,
            standardController.setSystemBackSuppression(SystemBackSuppressionTarget.BOTH_EDGES),
        )
        assertEquals(
            SystemBackMutationResult.UnsupportedInStandardMode,
            standardController.restoreSystemBackGesture(),
        )

        val gateway = FakeGateway(installed = true, binderAlive = true, permissionGranted = true)
        val binder = FakeBinderPort()
        val shell = FakeShellPort()
        val controller = ShizukuController(
            standardFallback = standardController,
            gateway = gateway,
            binderPort = binder,
            shellPort = shell,
        )

        // 1. Disabled opt-in -> StandardOnly, zero IPC/shell
        gateway.resetCounters()
        assertEquals(SystemBackGestureState(), controller.querySystemBackGestureState())
        assertEquals(
            SystemBackMutationResult.UnsupportedInStandardMode,
            controller.setSystemBackSuppression(SystemBackSuppressionTarget.LEFT_ONLY),
        )
        assertEquals(
            SystemBackMutationResult.UnsupportedInStandardMode,
            controller.restoreSystemBackGesture(),
        )
        assertFalse(controller.shouldAutoRestoreSystemBack())
        assertTrue(shell.commands.isEmpty())
        assertEquals(0, gateway.installedCalls)
        assertEquals(0, gateway.pingCalls)

        // 2. Enabled opt-in but PERMISSION_REQUIRED -> UnsupportedInStandardMode, zero shell
        gateway.permissionGranted = false
        controller.setOptInEnabled(true)
        assertEquals(PrivilegedCapabilityState.StandardOnly, controller.capabilityState)
        assertEquals(SystemBackGestureState(), controller.querySystemBackGestureState())
        assertEquals(
            SystemBackMutationResult.UnsupportedInStandardMode,
            controller.setSystemBackSuppression(SystemBackSuppressionTarget.BOTH_EDGES),
        )
        assertEquals(
            SystemBackMutationResult.UnsupportedInStandardMode,
            controller.restoreSystemBackGesture(),
        )
        assertTrue(shell.commands.isEmpty())

        // 3. Degraded (open Circuit Breaker) -> UnsupportedInStandardMode, zero shell
        gateway.permissionGranted = true
        controller.refreshStatus()
        controller.onBinderDead()
        assertTrue(controller.capabilityState is PrivilegedCapabilityState.Degraded)
        assertEquals(SystemBackGestureState(), controller.querySystemBackGestureState())
        assertEquals(
            SystemBackMutationResult.UnsupportedInStandardMode,
            controller.setSystemBackSuppression(SystemBackSuppressionTarget.RIGHT_ONLY),
        )
        assertTrue(shell.commands.isEmpty())
    }

    @Test
    fun parseBackGestureInsetValueAndQuerySyncsColdStartMemoryAcrossTransientTimeout() {
        assertEquals(null to false, ShizukuController.parseBackGestureInsetValue("null"))
        assertEquals(null to false, ShizukuController.parseBackGestureInsetValue("NULL\n"))
        assertEquals(null to false, ShizukuController.parseBackGestureInsetValue(""))
        assertEquals(null to false, ShizukuController.parseBackGestureInsetValue("   "))
        assertEquals("1.0" to false, ShizukuController.parseBackGestureInsetValue("1.0\n"))
        assertEquals("0.75" to false, ShizukuController.parseBackGestureInsetValue(" 0.75 "))
        assertEquals("-1" to true, ShizukuController.parseBackGestureInsetValue("-1\n"))
        assertEquals("-1.0" to true, ShizukuController.parseBackGestureInsetValue("-1.0"))
        assertEquals("0" to true, ShizukuController.parseBackGestureInsetValue("0"))
        assertEquals("NaN" to false, ShizukuController.parseBackGestureInsetValue("NaN"))
        assertEquals("-Infinity" to false, ShizukuController.parseBackGestureInsetValue("-Infinity"))
        assertEquals("bad_val" to false, ShizukuController.parseBackGestureInsetValue("bad_val"))

        var leftSetting = "-1"
        var rightSetting = "1.0"
        val shell = FakeShellPort { argv, _ ->
            when (argv) {
                listOf("settings", "get", "secure", ShizukuController.SETTING_BACK_GESTURE_INSET_LEFT) ->
                    ShellCommandResult(0, leftSetting)
                listOf("settings", "get", "secure", ShizukuController.SETTING_BACK_GESTURE_INSET_RIGHT) ->
                    ShellCommandResult(0, rightSetting)
                else -> error("Unexpected argv $argv")
            }
        }
        val controller = ShizukuController(
            standardFallback = RecordingFallbackController(),
            gateway = FakeGateway(),
            binderPort = FakeBinderPort(),
            shellPort = shell,
        )
        controller.setOptInEnabled(true)

        // Cold-start query detects persisted -1 and syncs anti-lockout flag
        val state1 = controller.querySystemBackGestureState()
        assertTrue(state1.isKnown)
        assertTrue(state1.isLeftDisabled)
        assertFalse(state1.isRightDisabled)
        assertEquals(SystemBackSuppressionTarget.LEFT_ONLY, state1.activeSuppressionTarget)
        assertTrue(state1.hasAnyEdgeDisabled)
        assertEquals(state1, controller.diagnosticsSnapshot.systemBackState)
        assertTrue(controller.shouldAutoRestoreSystemBack())

        // Subsequent transient timeout clears diagnostics isKnown but MUST preserve anti-lockout memory
        shell.handler = { _, _ -> ShellCommandResult(exitCode = -1, stdout = "", timedOut = true) }
        val errState = controller.querySystemBackGestureState()
        assertFalse(errState.isKnown)
        assertEquals("shell_settings_get_timeout", errState.lastError)
        assertEquals(errState, controller.diagnosticsSnapshot.systemBackState)
        assertEquals(PrivilegedCapabilityState.ShizukuReady, controller.capabilityState)
        assertFalse(controller.diagnosticsSnapshot.isCircuitBreakerOpen)
        assertTrue(controller.shouldAutoRestoreSystemBack())

        // Once device reports both active again, anti-lockout flag clears cleanly
        leftSetting = "null"
        rightSetting = "1.0"
        shell.handler = { argv, _ ->
            when (argv.last()) {
                ShizukuController.SETTING_BACK_GESTURE_INSET_LEFT -> ShellCommandResult(0, leftSetting)
                else -> ShellCommandResult(0, rightSetting)
            }
        }
        val activeState = controller.querySystemBackGestureState()
        assertTrue(activeState.isKnown)
        assertFalse(activeState.hasAnyEdgeDisabled)
        assertEquals(SystemBackSuppressionTarget.NONE, activeState.activeSuppressionTarget)
        assertFalse(controller.shouldAutoRestoreSystemBack())
    }

    @Test
    fun privileged4DCycleAppliesAllTargetsWithReadBackAndRestoresCleanly() {
        var leftStored: String? = null
        var rightStored: String? = null
        val shell = FakeShellPort { argv, _ ->
            when (argv) {
                listOf("settings", "put", "secure", ShizukuController.SETTING_BACK_GESTURE_INSET_LEFT, "-1") -> {
                    leftStored = "-1"
                    ShellCommandResult(0, "")
                }
                listOf("settings", "put", "secure", ShizukuController.SETTING_BACK_GESTURE_INSET_RIGHT, "-1") -> {
                    rightStored = "-1"
                    ShellCommandResult(0, "")
                }
                listOf("settings", "delete", "secure", ShizukuController.SETTING_BACK_GESTURE_INSET_LEFT) -> {
                    leftStored = null
                    ShellCommandResult(0, "Deleted 1 rows")
                }
                listOf("settings", "delete", "secure", ShizukuController.SETTING_BACK_GESTURE_INSET_RIGHT) -> {
                    rightStored = null
                    ShellCommandResult(0, "Deleted 1 rows")
                }
                listOf("settings", "get", "secure", ShizukuController.SETTING_BACK_GESTURE_INSET_LEFT) ->
                    ShellCommandResult(0, leftStored ?: "null")
                listOf("settings", "get", "secure", ShizukuController.SETTING_BACK_GESTURE_INSET_RIGHT) ->
                    ShellCommandResult(0, rightStored ?: "null")
                else -> error("Unexpected argv: $argv")
            }
        }
        val controller = ShizukuController(
            standardFallback = RecordingFallbackController(),
            gateway = FakeGateway(),
            binderPort = FakeBinderPort(),
            shellPort = shell,
        )
        controller.setOptInEnabled(true)

        val leftRes = controller.setSystemBackSuppression(SystemBackSuppressionTarget.LEFT_ONLY)
        assertTrue(leftRes is SystemBackMutationResult.Applied)
        assertEquals(
            SystemBackSuppressionTarget.LEFT_ONLY,
            (leftRes as SystemBackMutationResult.Applied).state.activeSuppressionTarget,
        )
        assertTrue(controller.shouldAutoRestoreSystemBack())
        assertEquals(
            listOf(
                listOf("settings", "put", "secure", ShizukuController.SETTING_BACK_GESTURE_INSET_LEFT, "-1"),
                listOf("settings", "delete", "secure", ShizukuController.SETTING_BACK_GESTURE_INSET_RIGHT),
                listOf("settings", "get", "secure", ShizukuController.SETTING_BACK_GESTURE_INSET_LEFT),
                listOf("settings", "get", "secure", ShizukuController.SETTING_BACK_GESTURE_INSET_RIGHT),
            ),
            shell.commands.map { it.first },
        )

        shell.commands.clear()
        val rightRes = controller.setSystemBackSuppression(SystemBackSuppressionTarget.RIGHT_ONLY)
        assertEquals(
            SystemBackSuppressionTarget.RIGHT_ONLY,
            (rightRes as SystemBackMutationResult.Applied).state.activeSuppressionTarget,
        )
        assertTrue(controller.shouldAutoRestoreSystemBack())

        val bothRes = controller.setSystemBackSuppression(SystemBackSuppressionTarget.BOTH_EDGES)
        assertEquals(
            SystemBackSuppressionTarget.BOTH_EDGES,
            (bothRes as SystemBackMutationResult.Applied).state.activeSuppressionTarget,
        )
        assertTrue(controller.shouldAutoRestoreSystemBack())

        val restoreRes = controller.restoreSystemBackGesture()
        assertEquals(
            SystemBackSuppressionTarget.NONE,
            (restoreRes as SystemBackMutationResult.Applied).state.activeSuppressionTarget,
        )
        assertFalse(controller.shouldAutoRestoreSystemBack())
        assertFalse(controller.diagnosticsSnapshot.systemBackState.hasAnyEdgeDisabled)
    }

    @Test
    fun privileged4DDetectsUnreflectedWriteAndNonFatalErrorsWithoutTrippingBreaker() {
        val binder = FakeBinderPort()
        val shell = FakeShellPort { argv, _ ->
            when (argv.getOrNull(1)) {
                "put", "delete" -> ShellCommandResult(0, "")
                "get" -> ShellCommandResult(0, "1.0") // ROM ignored write
                else -> error("Unexpected argv $argv")
            }
        }
        val controller = ShizukuController(
            standardFallback = RecordingFallbackController(),
            gateway = FakeGateway(),
            binderPort = binder,
            shellPort = shell,
        )
        controller.setOptInEnabled(true)

        // 1. Write returns exitCode=0, but read-back stays 1.0 -> FailedSafe("settings_write_not_reflected")
        val unreflected = controller.setSystemBackSuppression(SystemBackSuppressionTarget.BOTH_EDGES)
        assertTrue(unreflected is SystemBackMutationResult.FailedSafe)
        val unreflectedFail = unreflected as SystemBackMutationResult.FailedSafe
        assertEquals("settings_write_not_reflected", unreflectedFail.reason)
        assertTrue(unreflectedFail.state?.isKnown == true)
        assertEquals(PrivilegedCapabilityState.ShizukuReady, controller.capabilityState)
        assertFalse(controller.diagnosticsSnapshot.isCircuitBreakerOpen)
        assertFalse(controller.shouldAutoRestoreSystemBack())

        // 2. Non-fatal timeout on query skips second get, clears stale cache, leaves 4A active
        shell.commands.clear()
        shell.handler = { _, _ -> ShellCommandResult(exitCode = -1, stdout = "", timedOut = true) }
        val timeoutQuery = controller.querySystemBackGestureState()
        assertFalse(timeoutQuery.isKnown)
        assertEquals(1, shell.commands.size)
        assertEquals(PrivilegedCapabilityState.ShizukuReady, controller.capabilityState)
        assertEquals(LaunchAppResult.Launched(usedPrivilegedBypass = true), controller.launchApp("com.android.chrome"))

        // 3. Non-fatal failure on LEFT put skips RIGHT put so suppression is not widened
        shell.commands.clear()
        shell.handler = { argv, _ ->
            when {
                argv == listOf("settings", "put", "secure", ShizukuController.SETTING_BACK_GESTURE_INSET_LEFT, "-1") ->
                    ShellCommandResult(exitCode = 1, stdout = "", stderr = "write_error")
                argv.getOrNull(1) == "get" -> ShellCommandResult(0, "null")
                else -> error("RIGHT put must not run after LEFT put failed: $argv")
            }
        }
        val partialPutFail = controller.setSystemBackSuppression(SystemBackSuppressionTarget.BOTH_EDGES)
        assertTrue(partialPutFail is SystemBackMutationResult.FailedSafe)
        assertEquals(PrivilegedCapabilityState.ShizukuReady, controller.capabilityState)
        assertFalse(controller.diagnosticsSnapshot.isCircuitBreakerOpen)
        assertFalse(
            shell.commands.any {
                it.first == listOf("settings", "put", "secure", ShizukuController.SETTING_BACK_GESTURE_INSET_RIGHT, "-1")
            },
        )
    }

    @Test
    fun privileged4DPartialFailureDuringRestoreStillDeletesRightEdge() {
        val shell = FakeShellPort { argv, _ ->
            when (argv) {
                listOf("settings", "delete", "secure", ShizukuController.SETTING_BACK_GESTURE_INSET_LEFT) ->
                    ShellCommandResult(exitCode = -1, stdout = "", timedOut = true)
                listOf("settings", "delete", "secure", ShizukuController.SETTING_BACK_GESTURE_INSET_RIGHT) ->
                    ShellCommandResult(exitCode = 0, stdout = "")
                listOf("settings", "get", "secure", ShizukuController.SETTING_BACK_GESTURE_INSET_LEFT) ->
                    ShellCommandResult(exitCode = 0, stdout = "-1")
                listOf("settings", "get", "secure", ShizukuController.SETTING_BACK_GESTURE_INSET_RIGHT) ->
                    ShellCommandResult(exitCode = 0, stdout = "null")
                else -> error("Unexpected argv $argv")
            }
        }
        val controller = ShizukuController(
            standardFallback = RecordingFallbackController(),
            gateway = FakeGateway(),
            binderPort = FakeBinderPort(),
            shellPort = shell,
        )
        controller.setOptInEnabled(true)

        val res = controller.restoreSystemBackGesture()
        assertTrue(res is SystemBackMutationResult.FailedSafe)
        assertEquals(
            listOf(
                listOf("settings", "delete", "secure", ShizukuController.SETTING_BACK_GESTURE_INSET_LEFT),
                listOf("settings", "delete", "secure", ShizukuController.SETTING_BACK_GESTURE_INSET_RIGHT),
                listOf("settings", "get", "secure", ShizukuController.SETTING_BACK_GESTURE_INSET_LEFT),
                listOf("settings", "get", "secure", ShizukuController.SETTING_BACK_GESTURE_INSET_RIGHT),
            ),
            shell.commands.map { it.first },
        )
        assertEquals(PrivilegedCapabilityState.ShizukuReady, controller.capabilityState)
        assertFalse(controller.diagnosticsSnapshot.isCircuitBreakerOpen)
        assertTrue(controller.shouldAutoRestoreSystemBack())
    }

    @Test
    fun privileged4DFatalSecurityOrDeadBinderTripsBreakerAndClearsDiagnosticsState() {
        val shell = FakeShellPort { argv, _ ->
            when (argv.getOrNull(1)) {
                "put", "delete" -> ShellCommandResult(0, "")
                "get" -> ShellCommandResult(0, "-1")
                else -> error("Unexpected argv $argv")
            }
        }
        val gateway = FakeGateway()
        val controller = ShizukuController(
            standardFallback = RecordingFallbackController(),
            gateway = gateway,
            binderPort = FakeBinderPort(),
            shellPort = shell,
        )
        controller.setOptInEnabled(true)
        assertTrue(
            controller.setSystemBackSuppression(SystemBackSuppressionTarget.BOTH_EDGES)
                is SystemBackMutationResult.Applied,
        )
        assertTrue(controller.diagnosticsSnapshot.systemBackState.isKnown)

        // SecurityException in stdout while gateway is healthy does NOT trip breaker
        shell.handler = { _, _ -> ShellCommandResult(0, "java.lang.SecurityException: Permission denial") }
        val healthySecQuery = controller.querySystemBackGestureState()
        assertFalse(healthySecQuery.isKnown)
        assertEquals(PrivilegedCapabilityState.ShizukuReady, controller.capabilityState)
        assertFalse(controller.diagnosticsSnapshot.isCircuitBreakerOpen)
        assertTrue(controller.shouldAutoRestoreSystemBack())

        // Once gateway confirms permission/binder loss, SecurityException trips breaker & clears snapshot systemBackState
        gateway.permissionGranted = false
        val secQuery = controller.querySystemBackGestureState()
        assertFalse(secQuery.isKnown)
        assertTrue(controller.capabilityState is PrivilegedCapabilityState.Degraded)
        assertTrue(controller.diagnosticsSnapshot.isCircuitBreakerOpen)
        assertEquals(SystemBackGestureState(), controller.diagnosticsSnapshot.systemBackState)
        assertTrue(controller.shouldAutoRestoreSystemBack())

        // DeadObjectException during write also trips breaker
        val ctl2 = ShizukuController(
            standardFallback = RecordingFallbackController(),
            gateway = FakeGateway(),
            binderPort = FakeBinderPort(),
            shellPort = FakeShellPort { _, _ -> throw DeadObjectException("binder dead in 4D") },
        )
        ctl2.setOptInEnabled(true)
        val deadWrite = ctl2.setSystemBackSuppression(SystemBackSuppressionTarget.LEFT_ONLY)
        assertTrue(deadWrite is SystemBackMutationResult.FailedSafe)
        assertTrue(ctl2.capabilityState is PrivilegedCapabilityState.Degraded)
        assertTrue(ctl2.diagnosticsSnapshot.isCircuitBreakerOpen)
        assertEquals(SystemBackGestureState(), ctl2.diagnosticsSnapshot.systemBackState)
        assertTrue(ctl2.shouldAutoRestoreSystemBack())
    }

    @Test
    fun setOptInDisabledRestoresBothEdgesBestEffortOnlyWhenSuppressionWasActive() {
        val shell = FakeShellPort { argv, _ ->
            when (argv.getOrNull(1)) {
                "put", "delete" -> ShellCommandResult(0, "")
                "get" -> ShellCommandResult(0, "-1")
                else -> error("Unexpected argv $argv")
            }
        }
        val controller = ShizukuController(
            standardFallback = RecordingFallbackController(),
            gateway = FakeGateway(),
            binderPort = FakeBinderPort(),
            shellPort = shell,
        )

        // 1. No suppression active -> setOptInEnabled(false) runs 0 shell commands
        controller.setOptInEnabled(true)
        assertFalse(controller.shouldAutoRestoreSystemBack())
        shell.commands.clear()
        assertEquals(PrivilegedCapabilityState.StandardOnly, controller.setOptInEnabled(false))
        assertTrue(shell.commands.isEmpty())

        // 2. Suppression active + first delete throws -> still deletes BOTH edges & finishes StandardOnly
        controller.setOptInEnabled(true)
        assertTrue(
            controller.setSystemBackSuppression(SystemBackSuppressionTarget.BOTH_EDGES)
                is SystemBackMutationResult.Applied,
        )
        assertTrue(controller.shouldAutoRestoreSystemBack())

        shell.commands.clear()
        shell.handler = { argv, _ ->
            if (argv == listOf("settings", "delete", "secure", ShizukuController.SETTING_BACK_GESTURE_INSET_LEFT)) {
                throw ShizukuRemoteExecutionException("transient delete failure on left")
            }
            ShellCommandResult(0, "")
        }
        assertEquals(PrivilegedCapabilityState.StandardOnly, controller.setOptInEnabled(false))
        assertEquals(
            listOf(
                listOf("settings", "delete", "secure", ShizukuController.SETTING_BACK_GESTURE_INSET_LEFT),
                listOf("settings", "delete", "secure", ShizukuController.SETTING_BACK_GESTURE_INSET_RIGHT),
            ),
            shell.commands.map { it.first },
        )
        assertFalse(controller.shouldAutoRestoreSystemBack())
        assertEquals(SystemBackGestureState(), controller.diagnosticsSnapshot.systemBackState)
    }

    @Test
    fun querySystemBackGestureStateDiscardsStaleResultWhenEpochChangesMidFlight() {
        val enteredQuery = CountDownLatch(1)
        val allowQueryFinish = CountDownLatch(1)
        val shell = FakeShellPort { argv, _ ->
            if (argv == listOf("settings", "get", "secure", ShizukuController.SETTING_BACK_GESTURE_INSET_LEFT)) {
                enteredQuery.countDown()
                assertTrue(allowQueryFinish.await(3, TimeUnit.SECONDS))
                ShellCommandResult(0, "-1")
            } else {
                ShellCommandResult(0, "-1")
            }
        }
        val controller = ShizukuController(
            standardFallback = RecordingFallbackController(),
            gateway = FakeGateway(),
            binderPort = FakeBinderPort(),
            shellPort = shell,
        )
        controller.setOptInEnabled(true)

        val queryResult = AtomicReference<SystemBackGestureState?>()
        val queryThread = Thread {
            queryResult.set(controller.querySystemBackGestureState())
        }.apply {
            isDaemon = true
            start()
        }

        assertTrue(enteredQuery.await(3, TimeUnit.SECONDS))
        controller.onBinderDead()
        allowQueryFinish.countDown()
        queryThread.join(3_000L)

        assertFalse(queryThread.isAlive)
        assertTrue(queryResult.get()?.isKnown == true)
        assertTrue(controller.capabilityState is PrivilegedCapabilityState.Degraded)
        assertEquals(SystemBackGestureState(), controller.diagnosticsSnapshot.systemBackState)
        assertFalse(controller.shouldAutoRestoreSystemBack())
    }

    @Test
    fun writeAheadAndMutationLockPreventLockoutOnIntermediateFailureAndConcurrentOptOutOrRestore() {
        // (j.1) Intermediate failure: put left -1 succeeds, put right -1 fails, read-back times out ->
        //       write-ahead keeps shouldAutoRestoreSystemBack() == true
        val failingShell = FakeShellPort { argv, _ ->
            when (argv) {
                listOf("settings", "put", "secure", ShizukuController.SETTING_BACK_GESTURE_INSET_LEFT, "-1") ->
                    ShellCommandResult(0, "")
                listOf("settings", "put", "secure", ShizukuController.SETTING_BACK_GESTURE_INSET_RIGHT, "-1") ->
                    ShellCommandResult(1, "", "right_put_failed")
                listOf("settings", "get", "secure", ShizukuController.SETTING_BACK_GESTURE_INSET_LEFT) ->
                    ShellCommandResult(-1, "", timedOut = true)
                else -> error("Unexpected argv $argv")
            }
        }
        val ctlIntermediate = ShizukuController(
            standardFallback = RecordingFallbackController(),
            gateway = FakeGateway(),
            binderPort = FakeBinderPort(),
            shellPort = failingShell,
        )
        ctlIntermediate.setOptInEnabled(true)
        val interRes = ctlIntermediate.setSystemBackSuppression(SystemBackSuppressionTarget.BOTH_EDGES)
        assertTrue(interRes is SystemBackMutationResult.FailedSafe)
        assertTrue(ctlIntermediate.shouldAutoRestoreSystemBack())

        // (j.2a) Multithreaded race: setOptInEnabled(false) runs while setSystemBackSuppression(BOTH_EDGES)
        //        is inside put left -1 -> aborts put right -1 and executes both deletes strictly AFTER put left -1
        val raceLog = Collections.synchronizedList(mutableListOf<List<String>>())
        val leftPutStarted = CountDownLatch(1)
        val optOutUpdatedState = CountDownLatch(1)
        val optOutArmed = AtomicBoolean(false)
        val persistedMap = Collections.synchronizedMap(mutableMapOf<String, String?>())

        val raceShell = object : ShizukuShellPort {
            override fun executeCommand(argv: List<String>, timeoutMs: Long): ShellCommandResult {
                raceLog += argv
                val op = argv[1]
                val key = argv[3]
                if (op == "put" && key == ShizukuController.SETTING_BACK_GESTURE_INSET_LEFT) {
                    persistedMap[key] = argv[4]
                    leftPutStarted.countDown()
                    assertTrue(optOutUpdatedState.await(3, TimeUnit.SECONDS))
                    return ShellCommandResult(0, "")
                }
                if (op == "put") {
                    persistedMap[key] = argv[4]
                    return ShellCommandResult(0, "")
                }
                if (op == "delete") {
                    persistedMap.remove(key)
                    return ShellCommandResult(0, "")
                }
                return ShellCommandResult(0, persistedMap[key] ?: "null")
            }
        }
        val raceCtl = ShizukuController(
            standardFallback = RecordingFallbackController(),
            gateway = FakeGateway(),
            binderPort = FakeBinderPort(),
            shellPort = raceShell,
            onCapabilityChanged = { cap ->
                if (optOutArmed.get() && cap == PrivilegedCapabilityState.StandardOnly) {
                    optOutUpdatedState.countDown()
                }
            },
        )
        raceCtl.setOptInEnabled(true)
        optOutArmed.set(true)

        val mutResult = AtomicReference<SystemBackMutationResult?>()
        val mutThread = Thread {
            mutResult.set(raceCtl.setSystemBackSuppression(SystemBackSuppressionTarget.BOTH_EDGES))
        }.apply {
            isDaemon = true
            start()
        }

        assertTrue(leftPutStarted.await(3, TimeUnit.SECONDS))
        assertEquals(PrivilegedCapabilityState.StandardOnly, raceCtl.setOptInEnabled(false))
        mutThread.join(3_000L)

        assertFalse(mutThread.isAlive)
        assertEquals(SystemBackMutationResult.UnsupportedInStandardMode, mutResult.get())
        assertFalse(raceCtl.shouldAutoRestoreSystemBack())
        assertNull(persistedMap[ShizukuController.SETTING_BACK_GESTURE_INSET_LEFT])
        assertNull(persistedMap[ShizukuController.SETTING_BACK_GESTURE_INSET_RIGHT])
        assertEquals(
            listOf(
                listOf("settings", "put", "secure", ShizukuController.SETTING_BACK_GESTURE_INSET_LEFT, "-1"),
                listOf("settings", "delete", "secure", ShizukuController.SETTING_BACK_GESTURE_INSET_LEFT),
                listOf("settings", "delete", "secure", ShizukuController.SETTING_BACK_GESTURE_INSET_RIGHT),
            ),
            raceLog.toList(),
        )

        // (j.2b) Multithreaded race: restoreSystemBackGesture() invoked concurrently with setSystemBackSuppression(BOTH_EDGES)
        //        serializes under systemBackMutationLock so deletes run strictly AFTER puts
        val restoreRaceLog = Collections.synchronizedList(mutableListOf<List<String>>())
        val putStarted = CountDownLatch(1)
        val allowPutContinue = CountDownLatch(1)
        val restoreStore = Collections.synchronizedMap(mutableMapOf<String, String?>())
        val restoreRaceShell = object : ShizukuShellPort {
            override fun executeCommand(argv: List<String>, timeoutMs: Long): ShellCommandResult {
                restoreRaceLog += argv
                val op = argv[1]
                val key = argv[3]
                if (op == "put" && key == ShizukuController.SETTING_BACK_GESTURE_INSET_LEFT) {
                    restoreStore[key] = argv[4]
                    putStarted.countDown()
                    assertTrue(allowPutContinue.await(3, TimeUnit.SECONDS))
                    return ShellCommandResult(0, "")
                }
                if (op == "put") {
                    restoreStore[key] = argv[4]
                    return ShellCommandResult(0, "")
                }
                if (op == "delete") {
                    restoreStore.remove(key)
                    return ShellCommandResult(0, "")
                }
                return ShellCommandResult(0, restoreStore[key] ?: "null")
            }
        }
        val restoreCtl = ShizukuController(
            standardFallback = RecordingFallbackController(),
            gateway = FakeGateway(),
            binderPort = FakeBinderPort(),
            shellPort = restoreRaceShell,
        )
        restoreCtl.setOptInEnabled(true)

        val applyThread = Thread {
            restoreCtl.setSystemBackSuppression(SystemBackSuppressionTarget.BOTH_EDGES)
        }.apply {
            isDaemon = true
            start()
        }
        assertTrue(putStarted.await(3, TimeUnit.SECONDS))

        val restoreOutcome = AtomicReference<SystemBackMutationResult?>()
        val restoreThread = Thread {
            restoreOutcome.set(restoreCtl.restoreSystemBackGesture())
        }.apply {
            isDaemon = true
            start()
        }
        Thread.sleep(40L)
        allowPutContinue.countDown()

        applyThread.join(3_000L)
        restoreThread.join(3_000L)
        assertFalse(applyThread.isAlive)
        assertFalse(restoreThread.isAlive)
        assertEquals(
            SystemBackSuppressionTarget.NONE,
            (restoreOutcome.get() as SystemBackMutationResult.Applied).state.activeSuppressionTarget,
        )
        assertFalse(restoreCtl.shouldAutoRestoreSystemBack())
        assertNull(restoreStore[ShizukuController.SETTING_BACK_GESTURE_INSET_LEFT])
        assertNull(restoreStore[ShizukuController.SETTING_BACK_GESTURE_INSET_RIGHT])
        val lastPutIndex = restoreRaceLog.indexOfLast { it[1] == "put" }
        val firstDeleteIndex = restoreRaceLog.indexOfFirst { it[1] == "delete" }
        assertTrue(lastPutIndex >= 0 && firstDeleteIndex > lastPutIndex)
    }

    @Test
    fun privileged4ATransitionModesApplyNoAnimationFlagAndHybridFallbackRespectsPostHomeWindowWithoutUnderflow() {
        var nowMs = 0L
        val gateway = FakeGateway()
        val innerBinder = FakeBinderPort()
        val binderModes = mutableListOf<Triple<String, Boolean, AppLaunchTransitionMode>>()
        val binder = object : ShizukuBinderPort by innerBinder {
            override fun startActivityPrivileged(
                target: ResolvedComponentTarget,
                adjacent: Boolean,
                transitionMode: AppLaunchTransitionMode,
            ): Int {
                binderModes += Triple(target.packageName, adjacent, transitionMode)
                return innerBinder.startActivityPrivileged(target, adjacent)
            }
        }
        val shell = FakeShellPort()
        val fallbackCalls = mutableListOf<Triple<String, Boolean, AppLaunchTransitionMode>>()
        val fallbackStrategy = object : AppLaunchStrategy {
            override fun resolveLaunchTarget(packageName: String): Any? = "intent:$packageName"
            override fun startResolvedTarget(target: Any, flags: Int) {
                error("Transition-aware overload expected on StandardController")
            }
            override fun startResolvedTarget(target: Any, flags: Int, transitionMode: AppLaunchTransitionMode) {
                val pkg = (target as String).removePrefix("intent:")
                val adjacent = (flags and StandardController.ADJACENT_LAUNCH_FLAGS) ==
                    StandardController.ADJACENT_LAUNCH_FLAGS
                fallbackCalls += Triple(pkg, adjacent, transitionMode)
            }
        }
        val controller = ShizukuController(
            standardFallback = StandardController(fallbackStrategy),
            gateway = gateway,
            binderPort = binder,
            shellPort = shell,
            clock = PrivilegedClock { nowMs },
        )

        // 1. Before any Home tracker signal, bypass defaults to true for compatibility;
        //    calling notifyForegroundIsHome(false, 0L) must report false with ZERO Long underflow
        assertTrue(controller.effectivePostHomeBypassNeeded())
        controller.notifyForegroundIsHome(isHome = false, uptimeMs = 0L)
        assertFalse(controller.effectivePostHomeBypassNeeded())

        // Entering Home at 10_000L activates window until 10_500L + 5_500L (inclusive boundary)
        nowMs = 10_000L
        controller.notifyForegroundIsHome(isHome = true, uptimeMs = 10_000L)
        assertTrue(controller.effectivePostHomeBypassNeeded())

        nowMs = 10_500L
        controller.notifyForegroundIsHome(isHome = false, uptimeMs = 10_500L)
        assertTrue(controller.effectivePostHomeBypassNeeded())

        nowMs = 16_000L
        assertTrue(controller.effectivePostHomeBypassNeeded())

        nowMs = 16_001L
        assertFalse(controller.effectivePostHomeBypassNeeded())

        // notifyGlobalHomeDispatched resets window cleanly
        nowMs = 20_000L
        controller.notifyGlobalHomeDispatched(uptimeMs = 20_000L)
        assertTrue(controller.effectivePostHomeBypassNeeded())
        controller.notifyForegroundIsHome(isHome = false, uptimeMs = 20_200L)
        nowMs = 25_700L
        assertTrue(controller.effectivePostHomeBypassNeeded())
        nowMs = 25_701L
        assertFalse(controller.effectivePostHomeBypassNeeded())

        // Explicit constructor override takes precedence over tracker
        val explicitOffController = ShizukuController(
            standardFallback = StandardController(fallbackStrategy),
            gateway = FakeGateway(),
            binderPort = binder,
            shellPort = shell,
            clock = PrivilegedClock { 0L },
            isPostHomeBypassNeeded = { false },
        )
        assertFalse(explicitOffController.effectivePostHomeBypassNeeded())

        // 2. Opt-in OFF delegates to StandardController preserving transitionMode
        assertEquals(LaunchAppResult.Launched(false), controller.launchApp("com.app.std", AppLaunchTransitionMode.SYSTEM_DEFAULT))
        assertEquals(
            LaunchAppResult.Launched(false),
            controller.launchAppAdjacent("com.app.adj", AppLaunchTransitionMode.INSTANT_NONE),
        )
        assertEquals(
            listOf(
                Triple("com.app.std", false, AppLaunchTransitionMode.SYSTEM_DEFAULT),
                Triple("com.app.adj", true, AppLaunchTransitionMode.INSTANT_NONE),
            ),
            fallbackCalls,
        )

        // 3. ShizukuReady Binder Nivel 1 receives both transitionModes
        fallbackCalls.clear()
        controller.setOptInEnabled(true)
        for (mode in AppLaunchTransitionMode.entries) {
            assertEquals(LaunchAppResult.Launched(true), controller.launchApp("com.app.binder", mode))
            assertEquals(LaunchAppResult.Launched(true), controller.launchAppAdjacent("com.app.binder.adj", mode))
        }
        assertEquals(AppLaunchTransitionMode.entries.size * 2, binderModes.size)
        for (i in AppLaunchTransitionMode.entries.indices) {
            val mode = AppLaunchTransitionMode.entries[i]
            assertEquals(Triple("com.app.binder", false, mode), binderModes[i * 2])
            assertEquals(Triple("com.app.binder.adj", true, mode), binderModes[i * 2 + 1])
        }

        // 4. On Binder Hidden-API block: SYSTEM_DEFAULT and INSTANT_NONE execute Level-2 Shell
        //    (-f sets NO_ANIMATION_FLAG strictly for INSTANT_NONE) both inside and outside post-Home window
        innerBinder.onStartActivity = { _, _ -> throw ShizukuHiddenApiRestrictedException("blocked") }
        shell.commands.clear()
        fallbackCalls.clear()
        nowMs = 26_000L // > 5_500ms past 20_200L -> outside post-Home window
        assertFalse(controller.effectivePostHomeBypassNeeded())

        assertEquals(
            LaunchAppResult.Launched(usedPrivilegedBypass = true),
            controller.launchApp("com.app.instant", AppLaunchTransitionMode.INSTANT_NONE),
        )
        assertEquals(
            LaunchAppResult.Launched(usedPrivilegedBypass = true),
            controller.launchApp("com.app.default", AppLaunchTransitionMode.SYSTEM_DEFAULT),
        )
        assertEquals(2, shell.commands.size)
        val instantArgv = shell.commands[0].first
        val instantFlags = Integer.decode(instantArgv[instantArgv.indexOf("-f") + 1])
        assertTrue((instantFlags and ShizukuController.NO_ANIMATION_FLAG) != 0)

        val defaultArgv = shell.commands[1].first
        val defaultFlags = Integer.decode(defaultArgv[defaultArgv.indexOf("-f") + 1])
        assertEquals(0, defaultFlags and ShizukuController.NO_ANIMATION_FLAG)

        // Inside post-Home window -> INSTANT_NONE also runs 4A Shell bypass with NO_ANIMATION_FLAG
        shell.commands.clear()
        fallbackCalls.clear()
        controller.notifyGlobalHomeDispatched(uptimeMs = 26_100L)
        nowMs = 26_200L
        assertTrue(controller.effectivePostHomeBypassNeeded())
        assertEquals(
            LaunchAppResult.Launched(usedPrivilegedBypass = true),
            controller.launchApp("com.app.homebypass", AppLaunchTransitionMode.INSTANT_NONE),
        )
        assertEquals(1, shell.commands.size)
        assertTrue(fallbackCalls.isEmpty())
        assertEquals(PrivilegedCapabilityState.ShizukuReady, controller.capabilityState)
    }

    @Test
    fun parseShellStackListIgnoresAndroid17HiddenTasksDetailLinesAndPrioritizesVisibleLiveTopTask() {
        val android17RecentsDump = """
            ACTIVITY MANAGER RECENT TASKS (dumpsys activity recents)
            mHiddenTasks=[Task{39f6b31 #80979 type=standard A=10195:com.android.chrome U=0 visible=true visibleRequested=true mode=fullscreen translucent=false sz=1}, Task{44a1102 #80980 type=standard A=10201:org.telegram.messenger U=0 visible=true sz=1}]
            Recent tasks:
            * Recent #0: Task{747a30 #81099 type=standard A=10288:com.twitter.android U=0 visible=false visibleRequested=false mode=fullscreen translucent=true sz=1}
              Activities:
                TaskRecord{...}
                mAdjacentTaskFragment=Task{dead01 #99999 type=standard A=10195:com.stale.adjacent U=0 visible=true sz=1}
            * Recent #1: Task{918b20 #81105 type=standard A=10195:com.android.chrome U=0 visible=true visibleRequested=true mode=fullscreen translucent=false sz=2}
            * Recent #2: Task{512c10 #81106 type=standard A=10300:com.spotify.music U=0 visible=true sz=0}
        """.trimIndent()

        val parsed = ShizukuController.parseShellStackList(android17RecentsDump)
        assertEquals(
            listOf(
                ObservedRunningTask(81099, "com.twitter.android", isVisible = false, hasLiveActivities = true),
                ObservedRunningTask(81105, "com.android.chrome", isVisible = true, hasLiveActivities = true),
                ObservedRunningTask(81106, "com.spotify.music", isVisible = false, hasLiveActivities = false),
            ),
            parsed,
        )

        // End-to-end 4B snapshot via Shell fallback prioritizes isVisible && hasLiveActivities (#81105 com.android.chrome)
        // over hidden #81099 com.twitter.android or empty #81106 com.spotify.music
        var nowMs = 30_000L
        val gateway = FakeGateway()
        val binder = FakeBinderPort(
            onGetRunningTasks = { throw ShizukuHiddenApiRestrictedException("getTasks blocked") },
        )
        var currentDump = android17RecentsDump
        val shell = FakeShellPort(
            handler = { argv, _ ->
                if (argv == listOf("dumpsys", "activity", "recents")) {
                    ShellCommandResult(exitCode = 0, stdout = currentDump)
                } else {
                    ShellCommandResult(exitCode = 0, stdout = "")
                }
            },
        )
        val controller = ShizukuController(
            standardFallback = RecordingFallbackController(),
            gateway = gateway,
            binderPort = binder,
            shellPort = shell,
            clock = PrivilegedClock { nowMs },
            homePackagesProvider = { setOf("com.google.android.apps.nexuslauncher") },
        )
        controller.setOptInEnabled(true)

        val visibleSnap = controller.queryRunningTasksSnapshot()
        assertEquals("com.android.chrome", visibleSnap.topTaskPackage)
        assertTrue(visibleSnap.isTopTaskVisible)
        assertEquals(setOf("com.twitter.android", "com.android.chrome"), visibleSnap.runningPackages)

        // Counterexample: literal Android 17 dumpsys with nested ActivityRecord detail lines verifies
        // mHiddenTasks + mAdjacentTaskFragment exclusion while Activities: does not break #1
        nowMs += 3_000L
        currentDump = """
            ACTIVITY MANAGER RECENT TASKS (dumpsys activity recents)
              mHiddenTasks=[Task{39f6b31 #80979 type=standard A=10195:com.android.chrome}, Task{44a1b2c #80910 type=standard A=10200:com.spotify.music}]
              Recent tasks:
              * Recent #0: Task{747a30 #81099 type=standard A=10288:com.twitter.android}
                userId=0 effectiveUid=u0a288
                Activities:
                  ActivityRecord{112233 u0 com.twitter.android/.MainActivity t81099}
                mAdjacentTaskFragment=Task{9998887 #81001 type=standard A=10195:com.android.chrome}
              * Recent #1: Task{91bc23d #81055 type=standard A=10162:org.telegram.messenger U=0 visible=false sz=1}
        """.trimIndent()
        val detailParsed = ShizukuController.parseShellStackList(currentDump)
        assertEquals(
            listOf(
                ObservedRunningTask(81099, "com.twitter.android", isVisible = true, hasLiveActivities = true),
                ObservedRunningTask(81055, "org.telegram.messenger", isVisible = false, hasLiveActivities = true),
            ),
            detailParsed,
        )
        val detailSnap = controller.queryRunningTasksSnapshot()
        assertEquals("com.twitter.android", detailSnap.topTaskPackage)
        assertTrue(detailSnap.isTopTaskVisible)
        assertEquals(setOf("com.twitter.android", "org.telegram.messenger"), detailSnap.runningPackages)

        // Counterexample: when visible live tasks are only ownPackage/SystemUI and all external live tasks
        // are invisible, buildSnapshotFromTasks skips own/systemui, falls back to first live task for metadata,
        // and reports isTopTaskVisible = false so foreground arbitration does NOT overwrite MainActivity/Home.
        nowMs += 3_000L
        currentDump = """
            Recent tasks:
            * Recent #0: Task{aaa111 #700 type=standard A=10000:com.switchr.app U=0 visible=true sz=1}
            * Recent #1: Task{bbb111 #701 type=standard A=1000:com.android.systemui U=0 visible=true sz=1}
            * Recent #2: Task{ccc222 #702 type=standard A=10288:com.twitter.android U=0 visible=false sz=1}
            * Recent #3: Task{ddd333 #703 type=standard A=10195:com.android.chrome U=0 visible=false sz=2}
        """.trimIndent()
        val fallbackLiveSnap = controller.queryRunningTasksSnapshot()
        assertEquals("com.twitter.android", fallbackLiveSnap.topTaskPackage)
        assertFalse(fallbackLiveSnap.isTopTaskVisible)

        // Counterexample: multiline mHiddenTasks + empty Recent tasks returns zero tasks, null topTaskPackage, isTopTaskVisible=false
        val multilineHiddenOnly = """
            ACTIVITY MANAGER RECENT TASKS (dumpsys activity recents)
            mHiddenTasks=[
              Task{39f6b31 #80979 type=standard A=10195:com.android.chrome U=0 visible=true sz=1},
              Task{44a1102 #80980 type=standard A=10201:org.telegram.messenger U=0 visible=true sz=1}
            ]
            Recent tasks:
            Persisted TaskIds: #100 #101
        """.trimIndent()
        assertTrue(ShizukuController.parseShellStackList(multilineHiddenOnly).isEmpty())

        nowMs += 3_000L
        currentDump = multilineHiddenOnly
        val emptySnap = controller.queryRunningTasksSnapshot()
        assertNull(emptySnap.topTaskPackage)
        assertFalse(emptySnap.isTopTaskVisible)
        assertTrue(emptySnap.runningPackages.isEmpty())
    }

    @Test
    fun invalidateRunningTasksCacheAndPreIpcTimestampDefeatInFlightStaleSnapshots() {
        var nowMs = 1_995L
        val gateway = FakeGateway()
        var currentTasks = listOf(
            ObservedRunningTask(10, "com.android.chrome", isVisible = true),
            ObservedRunningTask(11, "com.twitter.android", isVisible = false),
        )
        val ipcStarted = CountDownLatch(1)
        val allowIpcFinish = CountDownLatch(1)
        var gateIpc = false
        val binder = FakeBinderPort(
            onGetRunningTasks = {
                if (gateIpc) {
                    ipcStarted.countDown()
                    assertTrue(allowIpcFinish.await(3, TimeUnit.SECONDS))
                }
                currentTasks
            },
        )
        val controller = ShizukuController(
            standardFallback = RecordingFallbackController(),
            gateway = gateway,
            binderPort = binder,
            shellPort = FakeShellPort(),
            clock = PrivilegedClock { nowMs },
        )
        controller.setOptInEnabled(true)

        // 1. Warm query populates cache; invalidateRunningTasksCache() forces re-query inside 2s TTL
        //    while preserving runningPackages / taskIdsByPackage and clearing topTaskPackage / isTopTaskVisible.
        val snap1 = controller.queryRunningTasksSnapshot()
        assertEquals("com.android.chrome", snap1.topTaskPackage)
        assertTrue(snap1.isTopTaskVisible)
        assertEquals(1_995L, snap1.capturedAtUptimeMs)
        assertFalse(controller.isRunningTasksCacheExpired())

        nowMs = 2_050L
        controller.invalidateRunningTasksCache()
        assertTrue(controller.isRunningTasksCacheExpired())
        val peekInvalidated = controller.peekCachedRunningTasksSnapshot()
        assertEquals(setOf("com.android.chrome", "com.twitter.android"), peekInvalidated.runningPackages)
        assertEquals(mapOf("com.android.chrome" to 10, "com.twitter.android" to 11), peekInvalidated.taskIdsByPackage)
        assertNull(peekInvalidated.topTaskPackage)
        assertFalse(peekInvalidated.isTopTaskVisible)

        // 2. Concurrent in-flight IPC started at t=2_100 ms, clock advances during IPC to 2_150 ms,
        //    and invalidateRunningTasksCache() fires mid-IPC -> commit MUST be discarded cleanly!
        nowMs = 2_100L
        gateIpc = true
        val inFlightResult = AtomicReference<RunningTasksSnapshot?>()
        val queryThread = Thread {
            inFlightResult.set(controller.queryRunningTasksSnapshot())
        }.apply {
            isDaemon = true
            start()
        }
        assertTrue(ipcStarted.await(3, TimeUnit.SECONDS))

        nowMs = 2_150L
        controller.invalidateRunningTasksCache()
        currentTasks = listOf(ObservedRunningTask(12, "com.whatsapp", isVisible = true))
        allowIpcFinish.countDown()
        queryThread.join(3_000L)
        assertFalse(queryThread.isAlive)

        // Cache stayed invalidated (not overwritten by stale Chrome IPC)
        assertTrue(controller.isRunningTasksCacheExpired())
        assertNull(controller.peekCachedRunningTasksSnapshot().topTaskPackage)
        assertNull(inFlightResult.get()?.topTaskPackage)

        // Next query stamps pre-IPC uptime (2_150 ms) even if clock advances to 2_200 ms during IPC
        gateIpc = false
        val slowBinder = object : ShizukuBinderPort by binder {
            override fun getRunningTasks(maxTasks: Int): List<ObservedRunningTask> {
                nowMs = 2_200L
                return currentTasks
            }
        }
        val preIpcController = ShizukuController(
            standardFallback = RecordingFallbackController(),
            gateway = gateway,
            binderPort = slowBinder,
            shellPort = FakeShellPort(),
            clock = PrivilegedClock { nowMs },
        )
        preIpcController.setOptInEnabled(true)
        nowMs = 1_995L
        val preStampedSnap = preIpcController.queryRunningTasksSnapshot()
        assertEquals(1_995L, preStampedSnap.capturedAtUptimeMs)
        assertTrue(preStampedSnap.isTopTaskVisible)
        assertEquals("com.whatsapp", preStampedSnap.topTaskPackage)

        // RunningTasksSnapshot copy/invoke defaults and invariants
        val rawNoTop = RunningTasksSnapshot(runningPackages = setOf("com.a"), topTaskPackage = null)
        assertFalse(rawNoTop.isTopTaskVisible)
        assertTrue(rawNoTop.copy(topTaskPackage = "com.a").isTopTaskVisible)
        val explicitInvisible = RunningTasksSnapshot(topTaskPackage = "com.a", isTopTaskVisible = false)
        assertFalse(explicitInvisible.isTopTaskVisible)
        assertFalse(explicitInvisible.copy(capturedAtUptimeMs = 50L).isTopTaskVisible)
        assertFalse(explicitInvisible.copy(topTaskPackage = null, isTopTaskVisible = true).isTopTaskVisible)
    }

    @Test
    fun multiProfileMdmIsolationFallbackPropagationAndWebApkParsing4B() {
        // 1. MDM cross-user SecurityException for userId=10 (binder+perm alive) keeps ShizukuReady for u0,
        //    delegates launchApp to StandardController with userId=10 & activityName, and fails-safe closeApp
        data class FallbackLaunch(val pkg: String, val userId: Int, val activityName: String?)
        val fallbackLaunches = mutableListOf<FallbackLaunch>()
        val fallbackCtrl = object : PrivilegedController {
            override val capabilityState: PrivilegedCapabilityState = PrivilegedCapabilityState.StandardOnly
            override val isForceCloseSupported: Boolean = false
            override fun launchApp(packageName: String): LaunchAppResult =
                launchApp(packageName, AppLaunchTransitionMode.SYSTEM_DEFAULT, AppProfileKey.PERSONAL_USER_ID, null)
            override fun launchApp(
                packageName: String,
                transitionMode: AppLaunchTransitionMode,
                userId: Int,
                activityName: String?,
            ): LaunchAppResult {
                fallbackLaunches += FallbackLaunch(packageName, userId, activityName)
                return LaunchAppResult.Launched(usedPrivilegedBypass = false)
            }
            override fun launchAppAdjacent(packageName: String): LaunchAppResult =
                launchAppAdjacent(packageName, AppLaunchTransitionMode.SYSTEM_DEFAULT, AppProfileKey.PERSONAL_USER_ID, null)
            override fun launchAppAdjacent(
                packageName: String,
                transitionMode: AppLaunchTransitionMode,
                userId: Int,
                activityName: String?,
            ): LaunchAppResult = launchApp(packageName, transitionMode, userId, activityName)
            override fun queryRunningPackages(): Set<String> = emptySet()
            override fun closeApp(packageName: String, taskId: Int?): CloseAppResult =
                closeApp(packageName, taskId, AppProfileKey.PERSONAL_USER_ID)
            override fun closeApp(packageName: String, taskId: Int?, userId: Int): CloseAppResult =
                CloseAppResult.UnsupportedInStandardMode(packageName)
        }
        val gateway = object : ShizukuRuntimeGateway {
            override fun isShizukuInstalled(): Boolean = true
            override fun pingBinder(): Boolean = true
            override fun isPermissionGranted(): Boolean = true
            override fun requestPermission(requestCode: Int): Boolean = true
            override fun resolveLaunchComponent(packageName: String): ResolvedComponentTarget =
                resolveLaunchComponent(packageName, AppProfileKey.PERSONAL_USER_ID, null)
            override fun resolveLaunchComponent(
                packageName: String,
                userId: Int,
                preferredActivityName: String?,
            ): ResolvedComponentTarget = ResolvedComponentTarget(
                packageName = packageName,
                activityClassName = preferredActivityName ?: "$packageName.MainActivity",
                userId = userId,
            )
        }
        val binder = object : ShizukuBinderPort {
            override fun startActivityPrivileged(target: ResolvedComponentTarget, adjacent: Boolean): Int {
                if (target.userId == 10) {
                    throw SecurityException("Permission Denial: INTERACT_ACROSS_USERS for user=10")
                }
                return 0
            }
            override fun getRunningTasks(maxTasks: Int): List<ObservedRunningTask> = listOf(
                ObservedRunningTask(77, "com.slack", isVisible = true, userId = 10),
                ObservedRunningTask(78, "com.slack", isVisible = false, userId = 0),
            )
            override fun forceStopPackage(packageName: String): Boolean =
                forceStopPackage(packageName, AppProfileKey.PERSONAL_USER_ID)
            override fun forceStopPackage(packageName: String, userId: Int): Boolean {
                if (userId == 10) {
                    throw SecurityException("Permission Denial: cannot forceStop user 10")
                }
                return true
            }
            override fun removeTask(taskId: Int): Boolean = true
        }
        val shell = FakeShellPort { argv, _ ->
            if (argv.contains("--user") && argv.contains("10")) {
                ShellCommandResult(
                    exitCode = 255,
                    stdout = "",
                    stderr = "SecurityException: Permission Denial: does not have permission to access user 10",
                )
            } else {
                ShellCommandResult(0, "")
            }
        }
        val controller = ShizukuController(
            standardFallback = fallbackCtrl,
            gateway = gateway,
            binderPort = binder,
            shellPort = shell,
        )
        controller.setOptInEnabled(true)

        val workLaunch = controller.launchApp("com.slack", AppLaunchTransitionMode.INSTANT_NONE, 10, "com.slack.WorkMain")
        assertEquals(LaunchAppResult.Launched(usedPrivilegedBypass = false), workLaunch)
        assertEquals(listOf(FallbackLaunch("com.slack", 10, "com.slack.WorkMain")), fallbackLaunches)
        assertEquals(PrivilegedCapabilityState.ShizukuReady, controller.capabilityState)
        assertFalse(controller.diagnosticsSnapshot.isCircuitBreakerOpen)

        val workClose = controller.closeApp("com.slack", taskId = 77, userId = 10)
        assertEquals(CloseAppResult.FailedSafe("com.slack", ShizukuController.CROSS_PROFILE_RESTRICTED_REASON), workClose)
        assertEquals(PrivilegedCapabilityState.ShizukuReady, controller.capabilityState)

        // Personal profile u0 keeps working via Shizuku after cross-user MDM denial and 4B tracks both profiles
        assertEquals(
            LaunchAppResult.Launched(usedPrivilegedBypass = true),
            controller.launchApp("com.slack", AppLaunchTransitionMode.SYSTEM_DEFAULT, 0),
        )
        val multiSnap = controller.queryRunningTasksSnapshot()
        assertEquals(AppProfileKey("com.slack", 10), multiSnap.topTaskApp)
        assertEquals(
            setOf(AppProfileKey("com.slack", 10), AppProfileKey("com.slack", 0)),
            multiSnap.runningApps,
        )
        assertEquals(77, multiSnap.taskIdsByApp[AppProfileKey("com.slack", 10)])
        assertEquals(78, multiSnap.taskIdsByApp[AppProfileKey("com.slack", 0)])

        // Shell 4A & 4C pass --user 10 when binder falls back cleanly
        val recordedShell = FakeShellPort { _, _ -> ShellCommandResult(0, "") }
        val shellSuccessCtl = ShizukuController(
            standardFallback = fallbackCtrl,
            gateway = gateway,
            binderPort = object : ShizukuBinderPort by binder {
                override fun startActivityPrivileged(target: ResolvedComponentTarget, adjacent: Boolean): Int =
                    throw ShizukuHiddenApiRestrictedException("hidden startActivityAsUser")
                override fun startActivityPrivileged(
                    target: ResolvedComponentTarget,
                    adjacent: Boolean,
                    transitionMode: AppLaunchTransitionMode,
                ): Int = throw ShizukuHiddenApiRestrictedException("hidden startActivityAsUser")
                override fun forceStopPackage(packageName: String, userId: Int): Boolean =
                    throw ShizukuHiddenApiRestrictedException("hidden forceStopPackage")
            },
            shellPort = recordedShell,
        )
        shellSuccessCtl.setOptInEnabled(true)
        assertEquals(
            LaunchAppResult.Launched(usedPrivilegedBypass = true),
            shellSuccessCtl.launchApp("com.slack", AppLaunchTransitionMode.SYSTEM_DEFAULT, 10),
        )
        assertEquals(CloseAppResult.Closed(removedFromRecents = true), shellSuccessCtl.closeApp("com.slack", 77, userId = 10))
        assertTrue(
            recordedShell.commands.any { (argv, _) ->
                argv.contains("start-activity") && argv.contains("--user") && argv.contains("10")
            },
        )
        assertTrue(
            recordedShell.commands.any { (argv, _) ->
                argv.contains("force-stop") && argv.contains("--user") && argv.contains("10")
            },
        )

        // Counterexample: SecurityException on u0 with healthy gateway keeps ShizukuReady,
        //                 with unhealthy gateway OR DeadObjectException on u10 MUST trip global Circuit Breaker!
        var personalPermGranted = true
        val personalSecGateway = object : ShizukuRuntimeGateway by gateway {
            override fun isPermissionGranted(): Boolean = personalPermGranted
        }
        val personalSecController = ShizukuController(
            standardFallback = fallbackCtrl,
            gateway = personalSecGateway,
            binderPort = object : ShizukuBinderPort by binder {
                override fun forceStopPackage(packageName: String, userId: Int): Boolean =
                    throw SecurityException("shizuku permission denied for u0")
            },
            shellPort = shell,
        )
        personalSecController.setOptInEnabled(true)
        assertTrue(personalSecController.closeApp("com.slack", null, 0) is CloseAppResult.FailedSafe)
        assertEquals(PrivilegedCapabilityState.ShizukuReady, personalSecController.capabilityState)
        personalPermGranted = false
        assertTrue(personalSecController.closeApp("com.slack", null, 0) is CloseAppResult.FailedSafe)
        assertTrue(personalSecController.capabilityState is PrivilegedCapabilityState.Degraded)

        val deadBinderController = ShizukuController(
            standardFallback = fallbackCtrl,
            gateway = gateway,
            binderPort = object : ShizukuBinderPort by binder {
                override fun forceStopPackage(packageName: String, userId: Int): Boolean =
                    throw DeadObjectException("binder died on u10")
            },
            shellPort = shell,
        )
        deadBinderController.setOptInEnabled(true)
        assertTrue(deadBinderController.closeApp("com.slack", null, 10) is CloseAppResult.FailedSafe)
        assertTrue(deadBinderController.capabilityState is PrivilegedCapabilityState.Degraded)

        // 2. parseShellStackList extracts U=10, inline userId=10, ignores RootTask, excludes mHiddenTasks, and preserves WebAPKs
        val mixedDump = """
            ACTIVITY MANAGER RECENT TASKS (dumpsys activity recents)
              mHiddenTasks=[Task{hidden1 #900 type=standard A=10100:org.chromium.webapk.hidden U=0 visible=true sz=1}]
              Recent tasks:
              * Recent #0: Task{aa11 #41 type=standard A=10294:org.chromium.webapk.a1b2c3 I=com.android.chrome/org.chromium.chrome.browser.webapps.SameTaskWebApkActivity U=0 visible=true sz=1}
              * Recent #1: Task{bb22 #42 type=standard A=10010:com.slack U=10 visible=false sz=1}
              * Recent #2: Task{cc33 #43 type=standard A=com.android.chrome sz=1}
                userId=10
                intent={cmp=org.chromium.webapk.childpwa/.Main}
        """.trimIndent()
        assertEquals(
            listOf(
                ObservedRunningTask(41, "org.chromium.webapk.a1b2c3", isVisible = true, hasLiveActivities = true, userId = 0, topActivityIsWebApkHost = true),
                ObservedRunningTask(42, "com.slack", isVisible = false, hasLiveActivities = true, userId = 10, topActivityIsWebApkHost = false),
                ObservedRunningTask(43, "org.chromium.webapk.childpwa", isVisible = true, hasLiveActivities = true, userId = 10, topActivityIsWebApkHost = false),
            ),
            ShizukuController.parseShellStackList(mixedDump),
        )

        val stackListDump = """
            RootTask id=1 bounds=[0,0][1080,2400] displayId=0 userId=0
              taskId=77: com.slack/.Main userId=10 visible=true bounds=[0,0][1080,2400]
              taskId=42: org.chromium.webapk.a1b2c3/.H2O topActivity=ComponentInfo{com.android.chrome/org.chromium.chrome.browser.webapps.SameTaskWebApkActivity} userId=0 visible=true
        """.trimIndent()
        assertEquals(
            listOf(
                ObservedRunningTask(77, "com.slack", isVisible = true, hasLiveActivities = true, userId = 10, topActivityIsWebApkHost = false),
                ObservedRunningTask(42, "org.chromium.webapk.a1b2c3", isVisible = true, hasLiveActivities = true, userId = 0, topActivityIsWebApkHost = true),
            ),
            ShizukuController.parseShellStackList(stackListDump),
        )
    }

    @Test
    fun privilegedSplitScreenExecutesWmShellMoveToSideStageAndHandlesCounterexamples() {
        var nowMs = 1_000L
        var sleepCalls = 0
        val sleeper = PrivilegedSleeper { ms ->
            sleepCalls++
            nowMs += ms
        }
        val fallback = RecordingFallbackController()
        var missingPackages = emptySet<AppProfileKey>()
        val gateway = object : ShizukuRuntimeGateway {
            override fun isShizukuInstalled(): Boolean = true
            override fun pingBinder(): Boolean = true
            override fun isPermissionGranted(): Boolean = true
            override fun requestPermission(requestCode: Int): Boolean = true
            override fun resolveLaunchComponent(packageName: String): ResolvedComponentTarget? =
                resolveLaunchComponent(packageName, AppProfileKey.PERSONAL_USER_ID, null)
            override fun resolveLaunchComponent(
                packageName: String,
                userId: Int,
                preferredActivityName: String?,
            ): ResolvedComponentTarget? {
                val key = AppProfileKey(packageName, userId)
                if (key in missingPackages) return null
                return ResolvedComponentTarget(
                    packageName = packageName,
                    activityClassName = preferredActivityName ?: "$packageName.MainActivity",
                    userId = userId,
                )
            }
        }

        val currentTasks = mutableListOf<ObservedRunningTask>()
        val launchHistory = mutableListOf<Pair<AppProfileKey, AppLaunchTransitionMode>>()
        val shellCommands = mutableListOf<List<String>>()
        var binderGetRunningTasksCalls = 0
        var pollStep = 0
        var wmShellHandler: (List<String>) -> ShellCommandResult = { _ -> ShellCommandResult(0, "") }

        val binder = object : ShizukuBinderPort {
            override fun startActivityPrivileged(target: ResolvedComponentTarget, adjacent: Boolean): Int =
                startActivityPrivileged(target, adjacent, AppLaunchTransitionMode.SYSTEM_DEFAULT)

            override fun startActivityPrivileged(
                target: ResolvedComponentTarget,
                adjacent: Boolean,
                transitionMode: AppLaunchTransitionMode,
            ): Int {
                val key = AppProfileKey(target.packageName, target.userId)
                launchHistory += key to transitionMode
                // Simulate tasks appearing after 1 poll step for launched cold apps
                pollStep = 0
                return 0
            }

            override fun getRunningTasks(maxTasks: Int): List<ObservedRunningTask> {
                binderGetRunningTasksCalls++
                pollStep++
                if (launchHistory.isNotEmpty() && pollStep >= 2) {
                    val (lastKey, _) = launchHistory.last()
                    if (currentTasks.none { it.packageName == lastKey.packageName && it.userId == lastKey.userId }) {
                        val nextId = 200 + launchHistory.size
                        currentTasks.add(
                            0,
                            ObservedRunningTask(
                                taskId = nextId,
                                packageName = lastKey.packageName,
                                isVisible = true,
                                hasLiveActivities = true,
                                userId = lastKey.userId,
                            ),
                        )
                    } else {
                        val existing = currentTasks.first { it.packageName == lastKey.packageName && it.userId == lastKey.userId }
                        currentTasks.remove(existing)
                        currentTasks.add(0, existing.copy(isVisible = true))
                    }
                }
                return currentTasks.toList()
            }

            override fun forceStopPackage(packageName: String): Boolean = true
            override fun removeTask(taskId: Int): Boolean = true
        }

        val shell = FakeShellPort { argv, _ ->
            shellCommands += argv
            wmShellHandler(argv)
        }

        val controller = ShizukuController(
            standardFallback = fallback,
            gateway = gateway,
            binderPort = binder,
            shellPort = shell,
            clock = PrivilegedClock { nowMs },
            ownPackageName = "com.switchr.app",
            homePackagesProvider = { setOf("com.google.android.apps.nexuslauncher") },
            sleeper = sleeper,
        )
        controller.setOptInEnabled(true)
        assertTrue(controller.capabilityState is PrivilegedCapabilityState.ShizukuReady)

        // 1. Happy path AppPair (both cold, multi-profile u0 + u10): launches secondary -> polls -> launches primary -> polls -> moveToSideStage
        val pairRes = controller.tryLaunchAppPairPrivileged(
            primaryPackageName = "com.primary.app",
            primaryUserId = 0,
            secondaryPackageName = "com.secondary.work",
            secondaryUserId = 10,
            transitionMode = AppLaunchTransitionMode.SYSTEM_DEFAULT,
        )!!
        assertTrue(pairRes.splitConfirmed)
        assertTrue(pairRes.primaryResult is LaunchAppResult.Launched)
        assertTrue(pairRes.secondaryResult is LaunchAppResult.Launched)
        assertTrue("Expected polling sleep for cold launch", sleepCalls >= 2)
        assertEquals(
            listOf(
                AppProfileKey("com.secondary.work", 10) to AppLaunchTransitionMode.INSTANT_NONE,
                AppProfileKey("com.primary.app", 0) to AppLaunchTransitionMode.SYSTEM_DEFAULT,
            ),
            launchHistory,
        )
        val secTaskId = 201 // first launched task
        assertEquals(
            listOf(
                listOf(
                    "/system/bin/dumpsys",
                    "activity",
                    "service",
                    "SystemUIService",
                    "WMShell",
                    "splitscreen",
                    "moveToSideStage",
                    secTaskId.toString(),
                    "1",
                ),
            ),
            shellCommands,
        )
        // 4B cache invalidated after split command (subsequent query within TTL hits Binder again)
        val callsBeforePostSplitQuery = binderGetRunningTasksCalls
        controller.queryRunningTasksSnapshot()
        assertEquals(callsBeforePostSplitQuery + 1, binderGetRunningTasksCalls)

        // 2. SingleApp split when target is ALREADY alive: executes moveToSideStage directly with zero relaunches
        launchHistory.clear()
        shellCommands.clear()
        sleepCalls = 0
        currentTasks.clear()
        currentTasks += ObservedRunningTask(101, "com.origin.app", isVisible = true, userId = 0)
        currentTasks += ObservedRunningTask(303, "com.warm.target", isVisible = false, userId = 0)
        val warmSingle = controller.tryLaunchSingleAppSplitScreenPrivileged(
            targetPackageName = "com.warm.target",
            targetUserId = 0,
            originPackageName = "com.origin.app",
            originUserId = 0,
        )!!
        assertTrue(warmSingle.splitConfirmed)
        assertTrue(launchHistory.isEmpty())
        assertEquals(
            listOf(
                listOf(
                    "/system/bin/dumpsys",
                    "activity",
                    "service",
                    "SystemUIService",
                    "WMShell",
                    "splitscreen",
                    "moveToSideStage",
                    "303",
                    "1",
                ),
            ),
            shellCommands,
        )

        // 3. SingleApp split when target is COLD: launches target, restores origin on top, moves target to side stage
        launchHistory.clear()
        shellCommands.clear()
        currentTasks.clear()
        currentTasks += ObservedRunningTask(101, "com.origin.app", isVisible = true, userId = 0)
        val coldSingle = controller.tryLaunchSingleAppSplitScreenPrivileged(
            targetPackageName = "com.cold.target",
            targetUserId = 10,
            originPackageName = "com.origin.app",
            originUserId = 0,
        )!!
        assertTrue(coldSingle.splitConfirmed)
        assertEquals(
            listOf(
                AppProfileKey("com.cold.target", 10),
                AppProfileKey("com.origin.app", 0),
            ),
            launchHistory.map { it.first },
        )
        assertEquals("201", shellCommands.single()[7])
        assertEquals("1", shellCommands.single()[8])

        // 4. Counterexample: missing primary aborts BEFORE launching secondary or calling WMShell
        launchHistory.clear()
        shellCommands.clear()
        missingPackages = setOf(AppProfileKey("com.missing.primary", 0))
        val abortedMissingPrimary = controller.tryLaunchAppPairPrivileged(
            primaryPackageName = "com.missing.primary",
            primaryUserId = 0,
            secondaryPackageName = "com.secondary.work",
            secondaryUserId = 10,
        )!!
        assertTrue(abortedMissingPrimary.primaryResult is LaunchAppResult.NotFound)
        assertTrue(abortedMissingPrimary.secondaryResult is LaunchAppResult.FailedSafe)
        assertFalse(abortedMissingPrimary.splitConfirmed)
        assertTrue(launchHistory.isEmpty())
        assertTrue(shellCommands.isEmpty())

        // 5. Counterexample: missing secondary launches primary once and returns NotFound for MRU healing (0 WMShell)
        missingPackages = setOf(AppProfileKey("com.missing.secondary", 0))
        val missingSecRes = controller.tryLaunchAppPairPrivileged(
            primaryPackageName = "com.primary.app",
            primaryUserId = 0,
            secondaryPackageName = "com.missing.secondary",
            secondaryUserId = 0,
        )!!
        assertTrue(missingSecRes.primaryResult is LaunchAppResult.Launched)
        assertTrue(missingSecRes.secondaryResult is LaunchAppResult.NotFound)
        assertFalse(missingSecRes.splitConfirmed)
        assertEquals(listOf(AppProfileKey("com.primary.app", 0)), launchHistory.map { it.first })
        assertTrue(shellCommands.isEmpty())

        // 6. Counterexample: WMShell returning error / exit!=0 reports splitConfirmed=false WITHOUT tripping Circuit Breaker
        missingPackages = emptySet()
        wmShellHandler = { ShellCommandResult(exitCode = 1, stdout = "Error: Invalid taskId", stderr = "") }
        val rejectedWmShell = controller.tryLaunchSingleAppSplitScreenPrivileged(
            targetPackageName = "com.primary.app",
            targetUserId = 0,
        )!!
        assertTrue(rejectedWmShell.targetResult is LaunchAppResult.Launched)
        assertFalse(rejectedWmShell.splitConfirmed)
        assertEquals(PrivilegedCapabilityState.ShizukuReady, controller.capabilityState)

        // 7. Counterexample: DeadObjectException thrown by shellPort trips Circuit Breaker cleanly
        wmShellHandler = { throw DeadObjectException("system_server died") }
        val deadWmShell = controller.tryLaunchSingleAppSplitScreenPrivileged(
            targetPackageName = "com.primary.app",
            targetUserId = 0,
        )!!
        assertFalse(deadWmShell.splitConfirmed)
        assertTrue(controller.capabilityState is PrivilegedCapabilityState.Degraded)
    }

    @Test
    fun runningTasksSnapshotPopulatesOrderedVisibleAppsAndClearsOnInvalidateAndCapabilityLoss() {
        var nowMs = 5_000L
        val appA = AppProfileKey("com.app.a", 0)
        val appBWork = AppProfileKey("com.app.b", 10)
        val appC = AppProfileKey("com.app.c", 0)
        val appNonLive = AppProfileKey("com.app.nonlive", 0)

        var ready = true
        val currentTasks = mutableListOf(
            ObservedRunningTask(10, appA.packageName, isVisible = true, hasLiveActivities = true, userId = appA.userId),
            ObservedRunningTask(11, appNonLive.packageName, isVisible = true, hasLiveActivities = false, userId = appNonLive.userId),
            ObservedRunningTask(12, appBWork.packageName, isVisible = true, hasLiveActivities = true, userId = appBWork.userId),
            ObservedRunningTask(13, appC.packageName, isVisible = false, hasLiveActivities = true, userId = appC.userId),
        )

        val fallback = RecordingFallbackController()
        val gateway = object : ShizukuRuntimeGateway {
            override fun isShizukuInstalled(): Boolean = true
            override fun pingBinder(): Boolean = ready
            override fun isPermissionGranted(): Boolean = ready
            override fun requestPermission(requestCode: Int): Boolean = true
            override fun resolveLaunchComponent(packageName: String): ResolvedComponentTarget? = null
        }
        val binder = object : ShizukuBinderPort {
            override fun startActivityPrivileged(target: ResolvedComponentTarget, adjacent: Boolean): Int = 0
            override fun getRunningTasks(maxTasks: Int): List<ObservedRunningTask> = currentTasks.toList()
            override fun forceStopPackage(packageName: String): Boolean = true
            override fun forceStopPackage(packageName: String, userId: Int): Boolean = true
            override fun removeTask(taskId: Int): Boolean = true
        }
        val controller = ShizukuController(
            standardFallback = fallback,
            gateway = gateway,
            binderPort = binder,
            shellPort = FakeShellPort { _, _ -> ShellCommandResult(0, "") },
            clock = PrivilegedClock { nowMs },
            ownPackageName = "com.switchr.app",
            homePackagesProvider = { setOf("com.google.android.apps.nexuslauncher") },
        )
        controller.setOptInEnabled(true)
        assertEquals(PrivilegedCapabilityState.ShizukuReady, controller.capabilityState)

        val snap = controller.queryRunningTasksSnapshot()
        assertEquals(listOf(appA, appBWork), snap.visibleApps.toList())
        assertTrue(appNonLive !in snap.visibleApps)
        assertTrue(appC !in snap.visibleApps)
        assertEquals(appA, snap.topTaskApp)

        // Default and copy semantics on RunningTasksSnapshot
        val singleSnap = RunningTasksSnapshot(topTaskPackage = "com.solo.app", isTopTaskVisible = true)
        assertEquals(setOf(AppProfileKey("com.solo.app", 0)), singleSnap.visibleApps)
        assertEquals(emptySet<AppProfileKey>(), singleSnap.copy(topTaskPackage = null, isTopTaskVisible = false).visibleApps)
        val multiCopy = singleSnap.copy(visibleApps = linkedSetOf(appA, appBWork))
        assertEquals(listOf(appA, appBWork), multiCopy.visibleApps.toList())

        // Closing one visible split app prunes it from visibleApps synchronously
        assertTrue(controller.closeApp(appA.packageName, 10, appA.userId) is CloseAppResult.Closed)
        assertEquals(listOf(appBWork), controller.peekCachedRunningTasksSnapshot().visibleApps.toList())

        // Cache invalidation must clear visibleApps immediately
        controller.invalidateRunningTasksCache()
        val afterInvalidate = controller.peekCachedRunningTasksSnapshot()
        assertEquals(emptySet<AppProfileKey>(), afterInvalidate.visibleApps)
        assertFalse(afterInvalidate.isTopTaskVisible)

        // Leaving ShizukuReady drops all running/visible state cleanly
        ready = false
        controller.refreshStatus()
        assertEquals(emptySet<AppProfileKey>(), controller.queryRunningTasksSnapshot().visibleApps)
    }

    @Test
    fun runningTasksSnapshotHostedFlagsAndShellRecentTasksPrecedenceIsolateThirdPartyTasks() {
        val gsa = HostedAppIdentityResolver.GSA_PACKAGE
        val gemini = HostedAppIdentityResolver.GEMINI_STUB_PACKAGE
        val lens = HostedAppIdentityResolver.LENS_STUB_PACKAGE
        val wallet = HostedAppIdentityResolver.WALLET_STUB_PACKAGE

        // 1. RunningTasksSnapshot equality, hashCode, copy, and clearing semantics with hosted flags
        val s1 = RunningTasksSnapshot(
            runningApps = setOf(AppProfileKey(gemini, 0)),
            topTaskPackage = gemini,
            isTopTaskVisible = true,
            topTaskIsHostedStub = true,
            topTaskIsExplicitHostOwn = false,
        )
        val s2 = s1.copy()
        assertEquals(s1, s2)
        assertEquals(s1.hashCode(), s2.hashCode())
        val sExplicit = s1.copy(
            topTaskPackage = gsa,
            topTaskIsHostedStub = false,
            topTaskIsExplicitHostOwn = true,
        )
        assertFalse(sExplicit.topTaskIsHostedStub)
        assertTrue(sExplicit.topTaskIsExplicitHostOwn)
        assertFalse(s1 == sExplicit)
        val cleared = sExplicit.copy(topTaskPackage = null, isTopTaskVisible = false)
        assertFalse(cleared.topTaskIsHostedStub)
        assertFalse(cleared.topTaskIsExplicitHostOwn)

        // 2. Concurrent Gemini (501) + Search (502) in Recent tasks + child userId=10 re-evaluation
        val installedPersonalOnly: (String, Int) -> Boolean = { pkg, uid ->
            uid == 0 && (pkg == gemini || pkg == lens || pkg == wallet)
        }
        val concurrentDump = """
            Recent tasks:
              * Recent #0: Task{a1 #501 type=standard A=10294:com.google.android.googlequicksearchbox U=0 visible=true sz=1}
                origActivity=com.google.android.apps.bard/.shellapp.BardEntryPointActivity
                topActivity=ComponentInfo{com.google.android.googlequicksearchbox/com.google.android.apps.search.assistant.surfaces.voice.robin.RobinActivity}
              * Recent #1: Task{a2 #502 type=standard A=10294:com.google.android.googlequicksearchbox U=0 visible=true sz=1}
                realActivity=com.google.android.googlequicksearchbox/.SearchActivity
                topActivity=ComponentInfo{com.google.android.googlequicksearchbox/.SearchActivity}
              * Recent #2: Task{a3 #503 type=standard A=10294:com.google.android.googlequicksearchbox visible=false sz=1}
                origActivity=com.google.android.apps.bard/.shellapp.BardEntryPointActivity
                userId=10
        """.trimIndent()
        val concurrentTasks = ShizukuController.parseShellStackList(concurrentDump, installedPersonalOnly)
        assertEquals(3, concurrentTasks.size)
        assertEquals(
            ObservedRunningTask(
                taskId = 501,
                packageName = gemini,
                isVisible = true,
                hasLiveActivities = true,
                userId = 0,
                topActivityIsHostedStub = true,
                topActivityIsExplicitHostOwn = false,
            ),
            concurrentTasks[0],
        )
        assertEquals(
            ObservedRunningTask(
                taskId = 502,
                packageName = gsa,
                isVisible = true,
                hasLiveActivities = true,
                userId = 0,
                topActivityIsHostedStub = false,
                topActivityIsExplicitHostOwn = true,
            ),
            concurrentTasks[1],
        )
        // #503 has child userId=10 where bard is NOT installed -> falls back to GSA@10 with (false, false)
        assertEquals(
            ObservedRunningTask(
                taskId = 503,
                packageName = gsa,
                isVisible = false,
                hasLiveActivities = true,
                userId = 10,
                topActivityIsHostedStub = false,
                topActivityIsExplicitHostOwn = false,
            ),
            concurrentTasks[2],
        )

        // 3. Counterexample #5: Third-party tasks MUST NEVER be hijacked by in-task GSA/GMS/Lens/Pay activities
        val thirdPartyRecentDump = """
            Recent tasks:
              * Recent #0: Task{b1 #701 type=standard A=10200:com.ubercab U=0 visible=true sz=2}
                realActivity=com.ubercab/.RiderActivity
                topActivity=ComponentInfo{com.google.android.gms/.gms.pay.main.PayActivity}
              * Recent #1: Task{b2 #702 type=standard A=10200:com.google.android.googlequicksearchbox U=0 visible=true sz=2}
                topActivity=ComponentInfo{com.google.android.googlequicksearchbox/com.google.ar.lens.LensShareActivity}
                realActivity=com.whatsapp/.HomeActivity
        """.trimIndent()
        val thirdPartyRecentTasks = ShizukuController.parseShellStackList(thirdPartyRecentDump, installedPersonalOnly)
        assertEquals(2, thirdPartyRecentTasks.size)
        assertEquals("com.ubercab", thirdPartyRecentTasks[0].packageName)
        assertFalse(thirdPartyRecentTasks[0].topActivityIsHostedStub)
        assertFalse(thirdPartyRecentTasks[0].topActivityIsExplicitHostOwn)
        assertEquals("com.whatsapp", thirdPartyRecentTasks[1].packageName)
        assertFalse(thirdPartyRecentTasks[1].topActivityIsHostedStub)
        assertFalse(thirdPartyRecentTasks[1].topActivityIsExplicitHostOwn)

        val thirdPartyStackListDump = """
            taskId=77: com.whatsapp/.Home U=0 visible=true topActivity=ComponentInfo{com.google.android.gms/.gms.pay.main.PayActivity}
            taskId=78: com.ubercab/.Main U=0 visible=true topActivity=ComponentInfo{com.google.android.googlequicksearchbox/.VoiceSearchActivity}
        """.trimIndent()
        val thirdPartyStackTasks = ShizukuController.parseShellStackList(thirdPartyStackListDump, installedPersonalOnly)
        assertEquals(2, thirdPartyStackTasks.size)
        assertEquals("com.whatsapp", thirdPartyStackTasks[0].packageName)
        assertFalse(thirdPartyStackTasks[0].topActivityIsHostedStub)
        assertFalse(thirdPartyStackTasks[0].topActivityIsExplicitHostOwn)
        assertEquals("com.ubercab", thirdPartyStackTasks[1].packageName)
        assertFalse(thirdPartyStackTasks[1].topActivityIsHostedStub)
        assertFalse(thirdPartyStackTasks[1].topActivityIsExplicitHostOwn)

        // 4. Counterexample #6: realActivity=.SearchActivity + sz=2 MUST NOT block topActivity=LensActivity
        //    nor claim topActivityIsExplicitHostOwn=true when topActivity is absent or CustomTabsActivity
        val multiActivityDump = """
            Recent tasks:
              * Recent #0: Task{c1 #801 type=standard A=10294:com.google.android.googlequicksearchbox U=0 visible=true sz=2}
                realActivity=com.google.android.googlequicksearchbox/.SearchActivity
                topActivity=ComponentInfo{com.google.android.googlequicksearchbox/com.google.ar.lens.LensActivity}
              * Recent #1: Task{c2 #802 type=standard A=10294:com.google.android.googlequicksearchbox U=0 visible=true sz=2}
                topActivity=ComponentInfo{com.google.android.googlequicksearchbox/com.google.ar.lens.LensActivity}
                realActivity=com.google.android.googlequicksearchbox/.SearchActivity
              * Recent #2: Task{c3 #803 type=standard A=10294:com.google.android.googlequicksearchbox U=0 visible=true sz=2}
                realActivity=com.google.android.googlequicksearchbox/.SearchActivity
              * Recent #3: Task{c4 #804 type=standard A=10294:com.google.android.googlequicksearchbox U=0 visible=true sz=2}
                realActivity=com.google.android.googlequicksearchbox/.SearchActivity
                topActivity=ComponentInfo{com.google.android.googlequicksearchbox/com.google.android.apps.gsa.customtabs.CustomTabsActivity}
        """.trimIndent()
        val multiTasks = ShizukuController.parseShellStackList(multiActivityDump, installedPersonalOnly)
        assertEquals(4, multiTasks.size)
        for (idx in 0..1) {
            assertEquals(lens, multiTasks[idx].packageName)
            assertTrue(multiTasks[idx].topActivityIsHostedStub)
            assertFalse(multiTasks[idx].topActivityIsExplicitHostOwn)
        }
        assertEquals(gsa, multiTasks[2].packageName)
        assertFalse(multiTasks[2].topActivityIsHostedStub)
        assertFalse(multiTasks[2].topActivityIsExplicitHostOwn)
        assertEquals(gsa, multiTasks[3].packageName)
        assertFalse(multiTasks[3].topActivityIsHostedStub)
        assertFalse(multiTasks[3].topActivityIsExplicitHostOwn)
    }

    @Test
    fun closeAppForHostedStubRefreshesAuthoritative4bAndFailsClosedOnStaleOrFailedRemoveTask() {
        val gsa = HostedAppIdentityResolver.GSA_PACKAGE
        val gemini = HostedAppIdentityResolver.GEMINI_STUB_PACKAGE
        val currentTasks = mutableListOf(
            ObservedRunningTask(501, gemini, isVisible = true, userId = 0, topActivityIsHostedStub = true),
            ObservedRunningTask(502, gsa, isVisible = false, userId = 0, topActivityIsExplicitHostOwn = true),
        )
        val forceStoppedPackages = mutableListOf<Pair<String, Int>>()
        val removedTaskIds = mutableListOf<Int>()
        var removeResult: (Int) -> Boolean = { true }

        val controller = ShizukuController(
            standardFallback = RecordingFallbackController(),
            gateway = object : ShizukuRuntimeGateway {
                override fun isShizukuInstalled(): Boolean = true
                override fun pingBinder(): Boolean = true
                override fun isPermissionGranted(): Boolean = true
                override fun requestPermission(requestCode: Int): Boolean = true
                override fun resolveLaunchComponent(packageName: String): ResolvedComponentTarget? = null
            },
            binderPort = object : ShizukuBinderPort {
                override fun startActivityPrivileged(target: ResolvedComponentTarget, adjacent: Boolean): Int = 0
                override fun getRunningTasks(maxTasks: Int): List<ObservedRunningTask> = currentTasks.toList()
                override fun forceStopPackage(packageName: String): Boolean = forceStopPackage(packageName, 0)
                override fun forceStopPackage(packageName: String, userId: Int): Boolean {
                    forceStoppedPackages += packageName to userId
                    return true
                }
                override fun removeTask(taskId: Int): Boolean {
                    removedTaskIds += taskId
                    return removeResult(taskId)
                }
            },
            shellPort = FakeShellPort { _, _ -> ShellCommandResult(0, "") },
            clock = PrivilegedClock { 5_000L },
            ownPackageName = "com.switchr.app",
            homePackagesProvider = { setOf("com.google.android.apps.nexuslauncher") },
            isHostedStubInstalled = { pkg, uid -> pkg == gemini && uid == 0 },
        )
        controller.setOptInEnabled(true)

        // Warm TTL cache with stale taskId = 501
        assertEquals(501, controller.queryRunningTasksSnapshot().taskIdsByApp[AppProfileKey(gemini, 0)])

        // (a) Already closed via Back/Recents: fresh 4B shows only GSA/502 -> Closed(false), 0 removeTask
        currentTasks.clear()
        currentTasks += ObservedRunningTask(502, gsa, isVisible = true, userId = 0, topActivityIsExplicitHostOwn = true)
        val alreadyClosed = controller.closeApp(gemini, taskId = 501, userId = 0)
        assertEquals(CloseAppResult.Closed(removedFromRecents = false), alreadyClosed)
        assertEquals(listOf(gemini to 0), forceStoppedPackages)
        assertTrue(removedTaskIds.isEmpty())

        // (b) Reopened under new taskId = 508 while caller passes stale taskId = 501:
        //     refreshes 4B despite warm cache, removes 508 (NEVER 501 or 502), force-stops ONLY bard
        forceStoppedPackages.clear()
        removedTaskIds.clear()
        currentTasks.clear()
        currentTasks += ObservedRunningTask(508, gemini, isVisible = true, userId = 0, topActivityIsHostedStub = true)
        currentTasks += ObservedRunningTask(502, gsa, isVisible = false, userId = 0, topActivityIsExplicitHostOwn = true)
        val reopenedClosed = controller.closeApp(gemini, taskId = 501, userId = 0)
        assertEquals(CloseAppResult.Closed(removedFromRecents = true), reopenedClosed)
        assertEquals(listOf(gemini to 0), forceStoppedPackages)
        assertEquals(listOf(508), removedTaskIds)

        // (c) Task 508 stays alive & removeTask(508) returns false -> FailedSafe("hosted_task_remove_failed"), NO prune!
        forceStoppedPackages.clear()
        removedTaskIds.clear()
        removeResult = { false }
        val failedClose = controller.closeApp(gemini, taskId = 508, userId = 0)
        assertEquals(CloseAppResult.FailedSafe(gemini, "hosted_task_remove_failed"), failedClose)
        assertEquals(listOf(gemini to 0), forceStoppedPackages)
        assertEquals(listOf(508), removedTaskIds)
        assertEquals(PrivilegedCapabilityState.ShizukuReady, controller.capabilityState)
    }

    private class FakeSecureSettingsPort(
        var granted: Boolean = false,
        var leftValue: String? = null,
        var rightValue: String? = null,
        var onCheckGranted: (() -> Boolean)? = null,
        var onGet: ((String) -> String?)? = null,
        var onPut: ((String, String) -> Boolean)? = null,
        var onDelete: ((String) -> Boolean)? = null,
    ) : SecureSettingsPort {
        val calls = Collections.synchronizedList(mutableListOf<String>())

        override fun isWriteSecureSettingsGranted(): Boolean {
            calls += "check"
            return onCheckGranted?.invoke() ?: granted
        }

        override fun getSecureString(key: String): String? {
            calls += "get:$key"
            ShizukuController.requireAllowedSecureSettingKey(key)
            onGet?.let { return it(key) }
            return when (key) {
                ShizukuController.SETTING_BACK_GESTURE_INSET_LEFT -> leftValue
                ShizukuController.SETTING_BACK_GESTURE_INSET_RIGHT -> rightValue
                else -> null
            }
        }

        override fun putSecureString(key: String, value: String): Boolean {
            calls += "put:$key=$value"
            ShizukuController.requireAllowedSecureSettingKey(key)
            onPut?.let { return it(key, value) }
            when (key) {
                ShizukuController.SETTING_BACK_GESTURE_INSET_LEFT -> leftValue = value
                ShizukuController.SETTING_BACK_GESTURE_INSET_RIGHT -> rightValue = value
            }
            return true
        }

        override fun deleteSecureSetting(key: String): Boolean {
            calls += "delete:$key"
            ShizukuController.requireAllowedSecureSettingKey(key)
            onDelete?.let { return it(key) }
            when (key) {
                ShizukuController.SETTING_BACK_GESTURE_INSET_LEFT -> leftValue = null
                ShizukuController.SETTING_BACK_GESTURE_INSET_RIGHT -> rightValue = null
            }
            return true
        }
    }

    @Test
    fun preTripGuardAndOpFailureBudgetBackoffIsolateClassesAndNeverDeadlockHalfOpen() {
        var nowMs = 1_000L
        val baseGateway = FakeGateway()
        val gateway = object : ShizukuRuntimeGateway by baseGateway {
            override fun resolveLaunchComponent(
                packageName: String,
                userId: Int,
                preferredActivityName: String?,
            ): ResolvedComponentTarget? =
                baseGateway.resolveLaunchComponent(packageName)?.copy(userId = userId)
        }
        val binder = FakeBinderPort(
            onStartActivity = { _, _ -> throw ShizukuHiddenApiRestrictedException("blocked") },
            onGetRunningTasks = { listOf(ObservedRunningTask(42, "org.telegram.messenger", isVisible = true)) },
            onForceStop = { true },
        )
        val shell = FakeShellPort { argv, _ ->
            when (argv.first()) {
                "cmd" -> ShellCommandResult(exitCode = -1, stdout = "", timedOut = true)
                "settings" -> ShellCommandResult(exitCode = 0, stdout = "null")
                else -> ShellCommandResult(exitCode = 0, stdout = "")
            }
        }
        val controller = ShizukuController(
            standardFallback = RecordingFallbackController(),
            gateway = gateway,
            binderPort = binder,
            shellPort = shell,
            clock = PrivilegedClock { nowMs },
            shellTimeoutMs = 2_500L,
            opFailureThreshold = 3,
            opFailureWindowMs = 15_000L,
            opBackoffCooldownMs = 10_000L,
        )
        controller.setOptInEnabled(true)

        // 1. K = 3 failures in LAUNCH within window open backoff ONLY for LAUNCH (global breaker stays closed!)
        repeat(3) { step ->
            nowMs += 1_000L
            assertEquals(LaunchAppResult.Launched(false), controller.launchApp("com.app.$step"))
        }
        assertEquals(PrivilegedCapabilityState.ShizukuReady, controller.capabilityState)
        assertFalse(controller.diagnosticsSnapshot.isCircuitBreakerOpen)

        // Call K+1 inside 10s cooldown short-circuits with 0 binder/shell/gateway calls while RUNNING_TASKS & FORCE_STOP stay operational
        binder.started.clear()
        shell.commands.clear()
        baseGateway.resetCounters()
        nowMs += 2_000L
        assertEquals(LaunchAppResult.Launched(false), controller.launchApp("com.app.shortcircuit"))
        assertTrue(binder.started.isEmpty())
        assertTrue(shell.commands.isEmpty())
        assertEquals(0, baseGateway.installedCalls)
        assertEquals(0, baseGateway.pingCalls)
        assertEquals(0, baseGateway.resolveComponentCalls)
        assertEquals(setOf("org.telegram.messenger"), controller.queryRunningPackages())
        assertEquals(CloseAppResult.Closed(removedFromRecents = false), controller.closeApp("com.spotify.music"))

        // 2. Concurrent half-open probe after cooldown admits EXACTLY 1 probe; failure re-arms 10s cooldown
        val probeEntered = CountDownLatch(1)
        val allowProbeFinish = CountDownLatch(1)
        val probeCount = AtomicInteger(0)
        shell.handler = { argv, _ ->
            if (argv.first() == "cmd") {
                probeCount.incrementAndGet()
                probeEntered.countDown()
                assertTrue(allowProbeFinish.await(3, TimeUnit.SECONDS))
                ShellCommandResult(exitCode = -1, stdout = "", timedOut = true)
            } else {
                ShellCommandResult(0, "")
            }
        }
        nowMs += 8_000L // 10_000 ms elapsed since failure #3
        val t1 = Thread { controller.launchApp("com.app.probe1") }.apply { isDaemon = true; start() }
        assertTrue(probeEntered.await(3, TimeUnit.SECONDS))
        // Concurrent second call short-circuits cleanly
        controller.launchApp("com.app.probe2")
        assertEquals(1, probeCount.get())
        allowProbeFinish.countDown()
        t1.join(3_000L)
        assertFalse(t1.isAlive)

        // Immediate retry after failed probe short-circuits (0 shell calls)
        shell.commands.clear()
        controller.launchApp("com.app.after_failed_probe")
        assertTrue(shell.commands.isEmpty())

        // 3. Counterexample (a): half-open LAUNCH ending in NotFound releases halfOpenProbeInFlight without re-arming backoff
        nowMs += 10_000L
        baseGateway.componentResolver = { null }
        assertEquals(LaunchAppResult.NotFound("com.app.missing"), controller.launchApp("com.app.missing"))
        baseGateway.componentResolver = { pkg -> ResolvedComponentTarget(pkg, "$pkg.MainActivity") }
        shell.handler = { _, _ -> ShellCommandResult(0, "") }
        // Immediately admitted and succeeds -> resets budget
        assertEquals(LaunchAppResult.Launched(true), controller.launchApp("com.app.recovered"))

        // 4. Counterexample (a2): half-open LAUNCH ending in CROSS_PROFILE_RESTRICTED releases probe & closes backoff
        repeat(3) {
            shell.handler = { _, _ -> ShellCommandResult(-1, "", timedOut = true) }
            controller.launchApp("com.app.trip$it")
        }
        nowMs += 10_000L
        shell.commands.clear()
        shell.handler = { _, _ ->
            ShellCommandResult(255, "", stderr = "SecurityException: Permission Denial: does not have permission to access user 10")
        }
        assertEquals(
            LaunchAppResult.Launched(false),
            controller.launchApp("com.slack", AppLaunchTransitionMode.SYSTEM_DEFAULT, 10),
        )
        assertTrue(
            shell.commands.any { it.first.contains("com.slack/com.slack.MainActivity") && it.first.contains("10") },
        )
        shell.handler = { _, _ -> ShellCommandResult(0, "") }
        assertEquals(LaunchAppResult.Launched(true), controller.launchApp("com.app.after_cross_profile"))

        // 5. Defensive lease expiry (2 * shellTimeoutMs): stalled probe past 5_000 ms admits a new probe safely
        repeat(3) {
            shell.handler = { _, _ -> ShellCommandResult(-1, "", timedOut = true) }
            controller.launchApp("com.app.stalltrip$it")
        }
        nowMs += 10_000L
        val stalledEntered = CountDownLatch(1)
        val releaseStalled = CountDownLatch(1)
        val firstStalled = AtomicBoolean(true)
        shell.handler = { _, _ ->
            if (firstStalled.compareAndSet(true, false)) {
                stalledEntered.countDown()
                assertTrue(releaseStalled.await(3, TimeUnit.SECONDS))
                ShellCommandResult(-1, "", timedOut = true)
            } else {
                ShellCommandResult(0, "")
            }
        }
        val stalledThread = Thread { controller.launchApp("com.app.stalled") }.apply { isDaemon = true; start() }
        assertTrue(stalledEntered.await(3, TimeUnit.SECONDS))
        nowMs += 5_000L // == 2 * shellTimeoutMs -> lease expires!
        assertEquals(LaunchAppResult.Launched(true), controller.launchApp("com.app.lease_recovery"))
        releaseStalled.countDown()
        stalledThread.join(3_000L)
        assertFalse(stalledThread.isAlive)
        // Stale stalled probe failure MUST NOT re-open backoff after the newer probe succeeded!
        assertEquals(LaunchAppResult.Launched(true), controller.launchApp("com.app.post_stale_probe"))

        // 6. Failure window resets after > 15_000 ms
        shell.handler = { _, _ -> ShellCommandResult(-1, "", timedOut = true) }
        controller.launchApp("com.app.w1")
        nowMs += 16_000L
        controller.launchApp("com.app.w2")
        controller.launchApp("com.app.w3")
        // Only 2 failures in new window -> still admitted!
        shell.handler = { _, _ -> ShellCommandResult(0, "") }
        assertEquals(LaunchAppResult.Launched(true), controller.launchApp("com.app.still_open"))

        // 7. Counterexample (b): SYSTEM_BACK_SHELL half-open probe ending in settings_write_not_reflected
        //    completes its own read-back, releases halfOpenProbeInFlight, and allows immediate retry;
        //    meanwhile restoreSystemBackGesture() always bypasses SYSTEM_BACK_SHELL backoff.
        val sysShell = FakeShellPort { _, _ -> ShellCommandResult(-1, "", timedOut = true) }
        val sysCtl = ShizukuController(
            standardFallback = RecordingFallbackController(),
            gateway = FakeGateway(),
            binderPort = FakeBinderPort(),
            shellPort = sysShell,
            clock = PrivilegedClock { nowMs },
            opFailureThreshold = 3,
            opFailureWindowMs = 15_000L,
            opBackoffCooldownMs = 10_000L,
        )
        sysCtl.setOptInEnabled(true)
        repeat(3) {
            assertFalse(sysCtl.querySystemBackGestureState().isKnown)
        }
        // Short-circuited query executes 0 shell commands
        sysShell.commands.clear()
        assertFalse(sysCtl.querySystemBackGestureState().isKnown)
        assertTrue(sysShell.commands.isEmpty())

        // Anti-lockout: restoreSystemBackGesture() bypasses backoff!
        sysShell.handler = { argv, _ ->
            when (argv.getOrNull(1)) {
                "delete" -> ShellCommandResult(0, "")
                "get" -> ShellCommandResult(0, "null")
                else -> ShellCommandResult(0, "")
            }
        }
        val bypassedRestore = sysCtl.restoreSystemBackGesture()
        assertTrue(bypassedRestore is SystemBackMutationResult.Applied)

        // Trip SYSTEM_BACK_SHELL again, advance past cooldown, return unreflected "1.0" on read-back
        sysShell.handler = { _, _ -> ShellCommandResult(-1, "", timedOut = true) }
        repeat(3) { assertFalse(sysCtl.querySystemBackGestureState().isKnown) }
        nowMs += 10_000L
        sysShell.handler = { argv, _ ->
            when (argv.getOrNull(1)) {
                "put", "delete" -> ShellCommandResult(0, "")
                "get" -> ShellCommandResult(0, "1.0")
                else -> ShellCommandResult(0, "")
            }
        }
        val unreflected = sysCtl.setSystemBackSuppression(SystemBackSuppressionTarget.BOTH_EDGES)
        assertEquals("settings_write_not_reflected", (unreflected as SystemBackMutationResult.FailedSafe).reason)
        assertTrue(unreflected.state?.isKnown == true)
        // Immediately next query is admitted (not wedged!)
        sysShell.commands.clear()
        val nextQuery = sysCtl.querySystemBackGestureState()
        assertTrue(nextQuery.isKnown)
        assertEquals(2, sysShell.commands.size)
    }

    @Test
    fun privileged4BNonFatalFailureReturnsNonAuthoritativeSnapshotWithoutAdvancingEpochOrCachingEmpty() {
        var nowMs = 1_000L
        val telegram = AppProfileKey("org.telegram.messenger", 0)
        val gsa = HostedAppIdentityResolver.GSA_PACKAGE
        val gemini = HostedAppIdentityResolver.GEMINI_STUB_PACKAGE
        var failBinder = false
        val binderCalls = AtomicInteger(0)
        val controller = ShizukuController(
            standardFallback = RecordingFallbackController(),
            gateway = FakeGateway(),
            binderPort = FakeBinderPort(
                onGetRunningTasks = {
                    binderCalls.incrementAndGet()
                    if (failBinder) {
                        throw ShizukuHiddenApiRestrictedException("blocked")
                    }
                    listOf(
                        ObservedRunningTask(42, telegram.packageName, isVisible = true, userId = 0),
                    )
                },
                onForceStop = { true },
                onRemoveTask = { false },
            ),
            shellPort = FakeShellPort { _, _ -> ShellCommandResult(-1, "", timedOut = true) },
            clock = PrivilegedClock { nowMs },
            runningTasksTtlMs = 2_000L,
            opFailureThreshold = 2,
            opBackoffCooldownMs = 10_000L,
            isHostedStubInstalled = { pkg, uid -> pkg == gemini && uid == 0 },
        )
        controller.setOptInEnabled(true)

        val warm = controller.queryRunningTasksSnapshot()
        assertTrue(warm.isAuthoritative)
        assertEquals(setOf(telegram), warm.runningApps)
        assertEquals(setOf(telegram), warm.visibleApps)
        assertEquals(mapOf(telegram to 42), warm.taskIdsByApp)
        assertEquals(1, binderCalls.get())

        // Equality/hashCode/toString reflect isAuthoritative
        val nonAuthCopy = warm.copy(isAuthoritative = false)
        assertFalse(nonAuthCopy.isAuthoritative)
        assertFalse(warm == nonAuthCopy)
        assertTrue(nonAuthCopy.toString().contains("isAuthoritative=false"))

        // Expire TTL and fail non-fatally -> returns isAuthoritative=false preserving runningApps/taskIdsByApp/visibleApps
        nowMs += 2_000L
        failBinder = true
        val fallback1 = controller.queryRunningTasksSnapshot()
        assertFalse(fallback1.isAuthoritative)
        assertEquals(setOf(telegram), fallback1.runningApps)
        assertEquals(mapOf(telegram to 42), fallback1.taskIdsByApp)
        assertEquals(setOf(telegram), fallback1.visibleApps)
        assertNull(fallback1.topTaskPackage)
        assertFalse(fallback1.isTopTaskVisible)
        assertTrue(controller.isRunningTasksCacheExpired())
        assertEquals(PrivilegedCapabilityState.ShizukuReady, controller.capabilityState)

        // Next call retries IPC immediately (did NOT cache empty for 2s!) and trips RUNNING_TASKS backoff at K=2
        nowMs += 100L
        val callsBeforeRetry = binderCalls.get()
        val fallback2 = controller.queryRunningTasksSnapshot()
        assertFalse(fallback2.isAuthoritative)
        assertEquals(callsBeforeRetry + 1, binderCalls.get())

        // Inside RUNNING_TASKS backoff, call short-circuits with 0 IPC while preserving fallback metadata
        val callsBeforeShort = binderCalls.get()
        val fallback3 = controller.queryRunningTasksSnapshot()
        assertFalse(fallback3.isAuthoritative)
        assertEquals(setOf(telegram), fallback3.runningApps)
        assertEquals(setOf(telegram), fallback3.visibleApps)
        assertEquals(callsBeforeShort, binderCalls.get())

        // Hosted stub closeApp fails closed when 4B refresh is non-authoritative
        val closeRes = controller.closeApp(gemini, taskId = 508, userId = 0)
        assertEquals(CloseAppResult.FailedSafe(gemini, "hosted_task_remove_failed"), closeRes)
        assertFalse(gsa == gemini)
    }

    @Test
    fun circuitBreakerStructuralTripSkipsAutoRecoveryAndRefreshStatusIsSingleFlight() {
        var nowMs = 1_000L

        // 1. Structural trip via gateway LinkageError -> 0 auto-recovery probes after >3s, no trip count inflation
        val linkageGw = FakeGateway()
        val linkageCtl = ShizukuController(
            standardFallback = RecordingFallbackController(),
            gateway = linkageGw,
            binderPort = FakeBinderPort(),
            shellPort = FakeShellPort(),
            clock = PrivilegedClock { nowMs },
            circuitRecoveryCooldownMs = 3_000L,
        )
        linkageGw.pingError = NoSuchMethodError("pingBinder drift")
        assertTrue(linkageCtl.setOptInEnabled(true) is PrivilegedCapabilityState.Degraded)
        assertEquals(1, linkageCtl.diagnosticsSnapshot.circuitTripCount)
        linkageGw.pingError = null
        linkageGw.resetCounters()
        nowMs += 10_000L
        assertTrue(linkageCtl.refreshStatus() is PrivilegedCapabilityState.Degraded)
        assertEquals(0, linkageGw.pingCalls)
        assertEquals(1, linkageCtl.diagnosticsSnapshot.circuitTripCount)
        assertEquals(PrivilegedCapabilityState.ShizukuReady, linkageCtl.onBinderReceived())

        // 2. Structural trip via Binder drift with shellPort == null -> 0 auto-recovery probes; reset recovers
        val noShellGw = FakeGateway()
        val noShellCtl = ShizukuController(
            standardFallback = RecordingFallbackController(),
            gateway = noShellGw,
            binderPort = FakeBinderPort(onStartActivity = { _, _ -> throw ShizukuHiddenApiRestrictedException("blocked") }),
            shellPort = null,
            clock = PrivilegedClock { nowMs },
            circuitRecoveryCooldownMs = 3_000L,
        )
        noShellCtl.setOptInEnabled(true)
        noShellCtl.launchApp("com.android.chrome")
        assertTrue(noShellCtl.diagnosticsSnapshot.isCircuitBreakerOpen)
        noShellGw.resetCounters()
        nowMs += 10_000L
        assertTrue(noShellCtl.refreshStatus() is PrivilegedCapabilityState.Degraded)
        assertEquals(0, noShellGw.pingCalls)
        assertEquals(PrivilegedCapabilityState.ShizukuReady, noShellCtl.resetCircuitBreakerAndProbe())

        // 3. Transient trip (onBinderDead): cooldown, single-flight post-cooldown, exception without tripCount inflation,
        //    clock skew elapsed < 0, setOptInEnabled(true) auto-recovery, and stateEpoch race discard
        val probeEntered = CountDownLatch(1)
        val allowProbeFinish = CountDownLatch(1)
        val pingCounter = AtomicInteger(0)
        var transientAlive = true
        var transientThrow: Throwable? = null
        var gateProbe = false
        val transientGw = object : ShizukuRuntimeGateway {
            override fun isShizukuInstalled(): Boolean = true
            override fun pingBinder(): Boolean {
                pingCounter.incrementAndGet()
                if (gateProbe) {
                    probeEntered.countDown()
                    assertTrue(allowProbeFinish.await(3, TimeUnit.SECONDS))
                }
                transientThrow?.let { throw it }
                return transientAlive
            }
            override fun isPermissionGranted(): Boolean = true
            override fun requestPermission(requestCode: Int): Boolean = true
            override fun resolveLaunchComponent(packageName: String): ResolvedComponentTarget? = null
        }
        val transientCtl = ShizukuController(
            standardFallback = RecordingFallbackController(),
            gateway = transientGw,
            binderPort = FakeBinderPort(),
            shellPort = FakeShellPort(),
            clock = PrivilegedClock { nowMs },
            circuitRecoveryCooldownMs = 3_000L,
        )
        transientCtl.setOptInEnabled(true)
        transientCtl.onBinderDead()
        assertEquals(1, transientCtl.diagnosticsSnapshot.circuitTripCount)
        pingCounter.set(0)

        // Inside cooldown -> 0 probes
        nowMs += 2_999L
        assertTrue(transientCtl.refreshStatus() is PrivilegedCapabilityState.Degraded)
        assertEquals(0, pingCounter.get())

        // Post-cooldown concurrent refreshStatus -> exactly 1 probe (single-flight)
        nowMs += 1L
        gateProbe = true
        transientAlive = false
        val t1 = Thread { transientCtl.refreshStatus() }.apply { isDaemon = true; start() }
        assertTrue(probeEntered.await(3, TimeUnit.SECONDS))
        assertTrue(transientCtl.refreshStatus() is PrivilegedCapabilityState.Degraded)
        assertEquals(1, pingCounter.get())
        allowProbeFinish.countDown()
        t1.join(3_000L)
        assertFalse(t1.isAlive)
        assertTrue(transientCtl.diagnosticsSnapshot.isCircuitBreakerOpen)
        assertEquals(1, transientCtl.diagnosticsSnapshot.circuitTripCount)

        // Exception during re-probe does NOT inflate circuitTripCount
        gateProbe = false
        nowMs += 3_000L
        transientThrow = IllegalStateException("transient ipc error")
        assertTrue(transientCtl.refreshStatus() is PrivilegedCapabilityState.Degraded)
        assertEquals(1, transientCtl.diagnosticsSnapshot.circuitTripCount)

        // Clock skew backward (elapsed < 0) permits probe and recovers via setOptInEnabled(true)
        transientThrow = null
        transientAlive = true
        nowMs = 100L
        assertEquals(PrivilegedCapabilityState.ShizukuReady, transientCtl.setOptInEnabled(true))
        assertFalse(transientCtl.diagnosticsSnapshot.isCircuitBreakerOpen)

        // Mid-probe opt-out discards stale probe result
        transientCtl.onBinderDead()
        val raceEntered = CountDownLatch(1)
        val allowRaceFinish = CountDownLatch(1)
        val raceGw = object : ShizukuRuntimeGateway by transientGw {
            override fun pingBinder(): Boolean {
                raceEntered.countDown()
                assertTrue(allowRaceFinish.await(3, TimeUnit.SECONDS))
                return true
            }
        }
        val raceCtl = ShizukuController(
            standardFallback = RecordingFallbackController(),
            gateway = raceGw,
            binderPort = FakeBinderPort(),
            shellPort = FakeShellPort(),
            clock = PrivilegedClock { nowMs },
            circuitRecoveryCooldownMs = 3_000L,
        )
        raceCtl.setOptInEnabled(true)
        raceCtl.onBinderDead()
        nowMs += 4_000L
        val raceThread = Thread { raceCtl.refreshStatus() }.apply { isDaemon = true; start() }
        assertTrue(raceEntered.await(3, TimeUnit.SECONDS))
        raceCtl.setOptInEnabled(false)
        allowRaceFinish.countDown()
        raceThread.join(3_000L)
        assertEquals(PrivilegedCapabilityState.StandardOnly, raceCtl.capabilityState)

        // isOptInEnabled == false makes 0 gateway probes
        pingCounter.set(0)
        transientCtl.setOptInEnabled(false)
        assertEquals(PrivilegedCapabilityState.StandardOnly, transientCtl.refreshStatus())
        assertEquals(0, pingCounter.get())

        // requestShizukuPermission invokes gateway even while circuit is open
        val permGw = FakeGateway(installed = true, binderAlive = true, permissionGranted = false)
        val permCtl = ShizukuController(
            standardFallback = RecordingFallbackController(),
            gateway = permGw,
            binderPort = FakeBinderPort(),
            shellPort = FakeShellPort(),
        )
        permCtl.setOptInEnabled(true)
        permCtl.onBinderDead()
        assertTrue(permCtl.diagnosticsSnapshot.isCircuitBreakerOpen)
        assertTrue(permCtl.requestShizukuPermission())
        assertEquals(1, permGw.requestPermissionCalls)

        // When permission is already granted while open, requestShizukuPermission closes breaker and returns true
        permGw.permissionGranted = true
        assertTrue(permCtl.requestShizukuPermission())
        assertEquals(PrivilegedCapabilityState.ShizukuReady, permCtl.capabilityState)
        assertFalse(permCtl.diagnosticsSnapshot.isCircuitBreakerOpen)
    }

    @Test
    fun secureSettingsPortAllowlistDirect4DCycleAndOptOutPreservation() {
        // 1. Strict allowlist & ADB command validation
        assertEquals(
            ShizukuController.SETTING_BACK_GESTURE_INSET_LEFT,
            ShizukuController.requireAllowedSecureSettingKey(ShizukuController.SETTING_BACK_GESTURE_INSET_LEFT),
        )
        assertEquals(
            ShizukuController.SETTING_BACK_GESTURE_INSET_RIGHT,
            ShizukuController.requireAllowedSecureSettingKey(ShizukuController.SETTING_BACK_GESTURE_INSET_RIGHT),
        )
        for (bad in listOf("", " ", "enabled_accessibility_services", "adb_enabled", " back_gesture_inset_scale_left", "BACK_GESTURE_INSET_SCALE_LEFT")) {
            val rejected = try {
                ShizukuController.requireAllowedSecureSettingKey(bad)
                false
            } catch (_: IllegalArgumentException) {
                true
            }
            assertTrue("Expected allowlist rejection for '$bad'", rejected)
        }
        assertEquals(
            "adb shell pm grant com.switchr.app android.permission.WRITE_SECURE_SETTINGS",
            ShizukuController.buildAdbGrantWriteSecureSettingsCommand(),
        )
        val badPkgRejected = try {
            ShizukuController.buildAdbGrantWriteSecureSettingsCommand("com.bad;reboot")
            false
        } catch (_: IllegalArgumentException) {
            true
        }
        assertTrue(badPkgRejected)

        // 2. Init never touches secureSettingsPort; full 4D cycle works with shizukuEnabled=false & uninstalled (0 shell/gateway)
        val wss = FakeSecureSettingsPort(granted = true, leftValue = null, rightValue = "1.0")
        val gateway = FakeGateway(installed = false, binderAlive = false, permissionGranted = false)
        val shell = FakeShellPort()
        val controller = ShizukuController(
            standardFallback = RecordingFallbackController(),
            gateway = gateway,
            binderPort = FakeBinderPort(),
            shellPort = shell,
            secureSettingsPort = wss,
        )
        assertTrue(wss.calls.isEmpty())
        assertFalse(controller.isWriteSecureSettingsGranted)

        // refreshStatus() with opt-in OFF refreshes WSS & systemBackState with 0 gateway/shell calls
        assertEquals(PrivilegedCapabilityState.StandardOnly, controller.refreshStatus())
        assertTrue(controller.isWriteSecureSettingsGranted)
        assertTrue(controller.isSystemBackControlAvailable)
        assertTrue(controller.diagnosticsSnapshot.isWriteSecureSettingsGranted)
        assertTrue(controller.diagnosticsSnapshot.isSystemBackControlAvailable)
        assertTrue(controller.diagnosticsSnapshot.systemBackState.isKnown)
        assertFalse(controller.shouldAutoRestoreSystemBack())
        assertEquals(0, gateway.installedCalls)
        assertTrue(shell.commands.isEmpty())

        val applied = controller.setSystemBackSuppression(SystemBackSuppressionTarget.BOTH_EDGES)
        assertTrue(applied is SystemBackMutationResult.Applied)
        assertEquals("-1", wss.leftValue)
        assertEquals("-1", wss.rightValue)
        assertTrue(controller.shouldAutoRestoreSystemBack())
        assertTrue(shell.commands.isEmpty())

        // Enabling Shizuku then encountering onBinderDead or setOptInEnabled(false) preserves WSS state & -1
        gateway.installed = true
        gateway.binderAlive = true
        gateway.permissionGranted = true
        controller.setOptInEnabled(true)
        assertEquals(PrivilegedCapabilityState.ShizukuReady, controller.capabilityState)
        controller.onBinderDead()
        assertTrue(controller.isSystemBackControlAvailable)
        assertTrue(controller.shouldAutoRestoreSystemBack())
        assertEquals("-1", wss.leftValue)
        assertEquals("-1", wss.rightValue)

        // refreshStatus() inside circuit cooldown still syncs WSS
        wss.leftValue = "1.0"
        assertTrue(controller.refreshStatus() is PrivilegedCapabilityState.Degraded)
        assertFalse(controller.diagnosticsSnapshot.systemBackState.isLeftDisabled)
        assertTrue(controller.diagnosticsSnapshot.systemBackState.isRightDisabled)
        assertTrue(controller.shouldAutoRestoreSystemBack())

        controller.setOptInEnabled(false)
        assertTrue(controller.shouldAutoRestoreSystemBack())
        assertEquals("-1", wss.rightValue)
        assertTrue(shell.commands.isEmpty())

        val restored = controller.restoreSystemBackGesture()
        assertTrue(restored is SystemBackMutationResult.Applied)
        assertNull(wss.leftValue)
        assertNull(wss.rightValue)
        assertFalse(controller.shouldAutoRestoreSystemBack())
        assertTrue(shell.commands.isEmpty())
    }

    @Test
    fun secureSettingsPortFallsBackToShizukuShellAndProtectsRightEdgeWithoutShizuku() {
        // 1. SecurityException on @hide key falls back to shellPort when ShizukuReady (query, LEFT write, RIGHT write)
        val stored = mutableMapOf<String, String?>()
        val wss = FakeSecureSettingsPort(
            granted = true,
            onGet = { throw SecurityException("hidden key denied") },
            onPut = { _, _ -> throw SecurityException("hidden key write denied") },
            onDelete = { _ -> throw SecurityException("hidden key delete denied") },
        )
        val shell = FakeShellPort { argv, _ ->
            when (argv.getOrNull(1)) {
                "put" -> {
                    stored[argv[3]] = argv[4]
                    ShellCommandResult(0, "")
                }
                "delete" -> {
                    stored.remove(argv[3])
                    ShellCommandResult(0, "")
                }
                "get" -> ShellCommandResult(0, stored[argv[3]] ?: "null")
                else -> error("Unexpected argv $argv")
            }
        }
        val controller = ShizukuController(
            standardFallback = RecordingFallbackController(),
            gateway = FakeGateway(),
            binderPort = FakeBinderPort(),
            shellPort = shell,
            secureSettingsPort = wss,
        )
        controller.setOptInEnabled(true)

        val fallbackQuery = controller.querySystemBackGestureState()
        assertTrue(fallbackQuery.isKnown)
        assertEquals(2, shell.commands.size)
        assertFalse(controller.diagnosticsSnapshot.isCircuitBreakerOpen)

        shell.commands.clear()
        val fallbackSet = controller.setSystemBackSuppression(SystemBackSuppressionTarget.BOTH_EDGES)
        assertTrue(fallbackSet is SystemBackMutationResult.Applied)
        assertEquals("-1", stored[ShizukuController.SETTING_BACK_GESTURE_INSET_LEFT])
        assertEquals("-1", stored[ShizukuController.SETTING_BACK_GESTURE_INSET_RIGHT])

        // RIGHT-only fallback after LEFT succeeds on SecureSettingsPort
        shell.commands.clear()
        var failRightOnly = true
        wss.onPut = { key, value ->
            if (failRightOnly && key == ShizukuController.SETTING_BACK_GESTURE_INSET_RIGHT) {
                throw SecurityException("right hidden")
            }
            stored[key] = value
            true
        }
        val rightFallback = controller.setSystemBackSuppression(SystemBackSuppressionTarget.BOTH_EDGES)
        assertTrue(rightFallback is SystemBackMutationResult.Applied)
        assertTrue(
            shell.commands.any {
                it.first == listOf("settings", "put", "secure", ShizukuController.SETTING_BACK_GESTURE_INSET_RIGHT, "-1")
            },
        )
        failRightOnly = false

        // 2. Without Shizuku: LEFT delete failure still executes RIGHT delete; LEFT put failure skips RIGHT put
        val deletedKeys = mutableListOf<String>()
        val putKeys = mutableListOf<String>()
        val noShizukuWss = FakeSecureSettingsPort(
            granted = true,
            onGet = { throw SecurityException("hidden") },
            onPut = { key, _ ->
                putKeys += key
                throw SecurityException("put denied")
            },
            onDelete = { key ->
                deletedKeys += key
                if (key == ShizukuController.SETTING_BACK_GESTURE_INSET_LEFT) {
                    throw SecurityException("left delete denied")
                }
                true
            },
        )
        val noShizukuCtl = ShizukuController(
            standardFallback = RecordingFallbackController(),
            gateway = FakeGateway(installed = false, binderAlive = false, permissionGranted = false),
            binderPort = FakeBinderPort(),
            shellPort = null,
            secureSettingsPort = noShizukuWss,
        )
        val restoreFail = noShizukuCtl.restoreSystemBackGesture()
        assertTrue(restoreFail is SystemBackMutationResult.FailedSafe)
        assertEquals(
            listOf(
                ShizukuController.SETTING_BACK_GESTURE_INSET_LEFT,
                ShizukuController.SETTING_BACK_GESTURE_INSET_RIGHT,
            ),
            deletedKeys,
        )

        val bothPutFail = noShizukuCtl.setSystemBackSuppression(SystemBackSuppressionTarget.BOTH_EDGES)
        assertTrue(bothPutFail is SystemBackMutationResult.FailedSafe)
        assertEquals(listOf(ShizukuController.SETTING_BACK_GESTURE_INSET_LEFT), putKeys)
        assertTrue(noShizukuCtl.shouldAutoRestoreSystemBack())
    }

    @Test
    fun grantWriteSecureSettingsViaShizukuValidatesArgvPreservesBinderAndFailsClosed() {
        val wss = FakeSecureSettingsPort(granted = false, leftValue = null, rightValue = "1.0")
        val gateway = FakeGateway()
        val published = mutableListOf<ShizukuDiagnosticsSnapshot>()
        val shell = FakeShellPort { argv, _ ->
            if (argv == listOf("pm", "grant", "com.switchr.app", ShizukuController.PERMISSION_WRITE_SECURE_SETTINGS)) {
                wss.granted = true
                ShellCommandResult(0, "")
            } else {
                error("Unexpected argv $argv")
            }
        }
        val controller = ShizukuController(
            standardFallback = RecordingFallbackController(),
            gateway = gateway,
            binderPort = FakeBinderPort(),
            shellPort = shell,
            ownPackageName = "com.switchr.app",
            secureSettingsPort = wss,
            onDiagnosticsPublished = { published += it },
        )

        // 1. Not ready -> ShizukuNotReady, 0 shell
        assertEquals(WriteSecureSettingsGrantResult.ShizukuNotReady, controller.grantWriteSecureSettingsViaShizuku())
        assertTrue(shell.commands.isEmpty())

        // 2. Ready -> grants via exact argv, preserves BINDER activeBackend, publishes diagnostics reactively
        controller.setOptInEnabled(true)
        assertEquals(ShizukuBackendKind.BINDER, controller.diagnosticsSnapshot.activeBackend)
        assertEquals(WriteSecureSettingsGrantResult.Granted, controller.grantWriteSecureSettingsViaShizuku())
        assertEquals(
            listOf(listOf("pm", "grant", "com.switchr.app", ShizukuController.PERMISSION_WRITE_SECURE_SETTINGS)),
            shell.commands.map { it.first },
        )
        assertEquals(ShizukuBackendKind.BINDER, controller.diagnosticsSnapshot.activeBackend)
        assertTrue(controller.isWriteSecureSettingsGranted)
        assertTrue(controller.isSystemBackControlAvailable)
        assertTrue(controller.diagnosticsSnapshot.systemBackState.isKnown)
        assertTrue(published.last().isWriteSecureSettingsGranted)

        // 3. AlreadyGranted executes 0 shell commands
        shell.commands.clear()
        assertEquals(WriteSecureSettingsGrantResult.AlreadyGranted, controller.grantWriteSecureSettingsViaShizuku())
        assertTrue(shell.commands.isEmpty())

        // 4. Invalid ownPackageName fails closed with 0 shell commands
        val badPkgShell = FakeShellPort()
        val badPkgCtl = ShizukuController(
            standardFallback = RecordingFallbackController(),
            gateway = FakeGateway(),
            binderPort = FakeBinderPort(),
            shellPort = badPkgShell,
            ownPackageName = "com.bad;rm",
            secureSettingsPort = FakeSecureSettingsPort(granted = false),
        )
        badPkgCtl.setOptInEnabled(true)
        assertEquals(
            WriteSecureSettingsGrantResult.FailedSafe("invalid_package_token"),
            badPkgCtl.grantWriteSecureSettingsViaShizuku(),
        )
        assertTrue(badPkgShell.commands.isEmpty())

        // 5. Post-condition failure: pm grant exits 0 but permission remains false
        val ungrantedWss = FakeSecureSettingsPort(granted = false)
        val postCheckCtl = ShizukuController(
            standardFallback = RecordingFallbackController(),
            gateway = FakeGateway(),
            binderPort = FakeBinderPort(),
            shellPort = FakeShellPort { _, _ -> ShellCommandResult(0, "") },
            secureSettingsPort = ungrantedWss,
        )
        postCheckCtl.setOptInEnabled(true)
        assertEquals(
            WriteSecureSettingsGrantResult.FailedSafe("permission_not_granted_after_pm_grant"),
            postCheckCtl.grantWriteSecureSettingsViaShizuku(),
        )
        assertFalse(postCheckCtl.isWriteSecureSettingsGranted)

        // 6. Timeout with dead gateway trips Circuit Breaker; missing ports fail safe
        val deadGw = FakeGateway()
        val timeoutCtl = ShizukuController(
            standardFallback = RecordingFallbackController(),
            gateway = deadGw,
            binderPort = FakeBinderPort(),
            shellPort = FakeShellPort { _, _ ->
                deadGw.binderAlive = false
                ShellCommandResult(-1, "", timedOut = true)
            },
            secureSettingsPort = FakeSecureSettingsPort(granted = false),
        )
        timeoutCtl.setOptInEnabled(true)
        assertEquals(
            WriteSecureSettingsGrantResult.FailedSafe("shell_pm_grant_timeout"),
            timeoutCtl.grantWriteSecureSettingsViaShizuku(),
        )
        assertTrue(timeoutCtl.diagnosticsSnapshot.isCircuitBreakerOpen)

        val noShellCtl = ShizukuController(
            standardFallback = RecordingFallbackController(),
            gateway = FakeGateway(),
            binderPort = FakeBinderPort(),
            shellPort = null,
            secureSettingsPort = FakeSecureSettingsPort(granted = false),
        )
        noShellCtl.setOptInEnabled(true)
        assertEquals(
            WriteSecureSettingsGrantResult.FailedSafe("shell_port_unavailable"),
            noShellCtl.grantWriteSecureSettingsViaShizuku(),
        )

        val noPortCtl = ShizukuController(
            standardFallback = RecordingFallbackController(),
            gateway = FakeGateway(),
            binderPort = FakeBinderPort(),
            shellPort = FakeShellPort(),
            secureSettingsPort = null,
        )
        noPortCtl.setOptInEnabled(true)
        assertEquals(
            WriteSecureSettingsGrantResult.FailedSafe("secure_settings_port_unavailable"),
            noPortCtl.grantWriteSecureSettingsViaShizuku(),
        )
    }

    @Test
    fun constructorValidationRejectsInvalidResilienceParameters() {
        val invalidCases = listOf<() -> ShizukuController>(
            {
                ShizukuController(
                    standardFallback = RecordingFallbackController(),
                    gateway = FakeGateway(),
                    binderPort = FakeBinderPort(),
                    circuitRecoveryCooldownMs = -1L,
                )
            },
            {
                ShizukuController(
                    standardFallback = RecordingFallbackController(),
                    gateway = FakeGateway(),
                    binderPort = FakeBinderPort(),
                    opFailureThreshold = 0,
                )
            },
            {
                ShizukuController(
                    standardFallback = RecordingFallbackController(),
                    gateway = FakeGateway(),
                    binderPort = FakeBinderPort(),
                    opFailureWindowMs = 0L,
                )
            },
            {
                ShizukuController(
                    standardFallback = RecordingFallbackController(),
                    gateway = FakeGateway(),
                    binderPort = FakeBinderPort(),
                    opBackoffCooldownMs = -1L,
                )
            },
        )
        for (factory in invalidCases) {
            val threw = try {
                factory()
                false
            } catch (_: IllegalArgumentException) {
                true
            }
            assertTrue("Expected IllegalArgumentException for invalid ShizukuController parameter", threw)
        }
    }
}
