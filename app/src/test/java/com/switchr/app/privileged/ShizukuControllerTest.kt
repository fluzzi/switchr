@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package com.switchr.app.privileged

import java.io.IOException
import java.lang.reflect.InvocationTargetException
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
            assertEquals(listOf("cmd", "activity", "stack", "list"), argv)
            ShellCommandResult(
                exitCode = 0,
                stdout = """
                    Task{abcd123 #99 visible=true type=standard A=10101:com.spotify.music U=0 StackGap}
                      * taskId=100: com.google.android.youtube/com.google.android.youtube.HomeActivity bounds=[0,0][1080,2400]
                """.trimIndent(),
            )
        }
        val snap2 = controller.queryRunningTasksSnapshot()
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
}
