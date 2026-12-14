package com.switchr.app.privileged

import android.app.ActivityManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.os.Process
import android.os.SystemClock
import android.util.Log
import androidx.datastore.core.DataStore
import androidx.datastore.core.handlers.ReplaceFileCorruptionHandler
import androidx.datastore.preferences.core.MutablePreferences
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import com.switchr.app.mru.AndroidHomePackageResolver
import com.switchr.app.mru.SwitchrMruStoreProvider
import com.switchr.app.service.SwitchrAccessibilityService
import java.io.BufferedReader
import java.io.Closeable
import java.io.File
import java.io.InputStream
import java.io.InputStreamReader
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method
import java.nio.charset.StandardCharsets
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import rikka.shizuku.Shizuku
import rikka.shizuku.ShizukuBinderWrapper
import rikka.shizuku.SystemServiceHelper

object PrivilegedPreferencesCodec {
    val KEY_SHIZUKU_ENABLED: Preferences.Key<Boolean> = booleanPreferencesKey("shizuku_enabled_v1")

    fun decode(prefs: Preferences): PrivilegedConfig = PrivilegedConfig(
        shizukuEnabled = prefs[KEY_SHIZUKU_ENABLED] ?: false,
    )

    fun writeTo(
        mutable: MutablePreferences,
        config: PrivilegedConfig,
    ) {
        mutable[KEY_SHIZUKU_ENABLED] = config.shizukuEnabled
    }
}

class DataStorePrivilegedConfigPersistence(
    private val dataStore: DataStore<Preferences>,
) : PrivilegedConfigPersistenceStore {
    override suspend fun readConfig(): PrivilegedConfig =
        PrivilegedPreferencesCodec.decode(dataStore.data.first())

    override suspend fun writeConfig(config: PrivilegedConfig) {
        dataStore.edit { mutable ->
            PrivilegedPreferencesCodec.writeTo(mutable, config)
        }
    }
}

fun createFileBackedPrivilegedDataStore(
    file: File,
    scope: CoroutineScope,
): DataStore<Preferences> = PreferenceDataStoreFactory.create(
    corruptionHandler = ReplaceFileCorruptionHandler { emptyPreferences() },
    scope = scope,
    produceFile = {
        file.parentFile?.mkdirs()
        file
    },
)

/**
 * Android runtime gateway wrapping public Shizuku status/permission APIs and PackageManager launch lookups.
 */
class AndroidShizukuRuntimeGateway(
    context: Context,
) : ShizukuRuntimeGateway {
    private val appContext: Context = context.applicationContext ?: context
    private val packageManager: PackageManager = appContext.packageManager

    override fun isShizukuInstalled(): Boolean = try {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            packageManager.getPackageInfo(
                ShizukuController.SHIZUKU_MANAGER_PACKAGE,
                PackageManager.PackageInfoFlags.of(0L),
            )
        } else {
            @Suppress("DEPRECATION")
            packageManager.getPackageInfo(ShizukuController.SHIZUKU_MANAGER_PACKAGE, 0)
        }
        true
    } catch (_: PackageManager.NameNotFoundException) {
        false
    } catch (_: RuntimeException) {
        false
    }

    override fun pingBinder(): Boolean {
        return !Shizuku.isPreV11() && Shizuku.pingBinder()
    }

    override fun isPermissionGranted(): Boolean {
        if (!pingBinder()) return false
        return try {
            Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
        } catch (e: LinkageError) {
            throw e
        } catch (_: SecurityException) {
            false
        } catch (_: IllegalStateException) {
            false
        } catch (_: RuntimeException) {
            false
        }
    }

    override fun requestPermission(requestCode: Int): Boolean {
        if (!pingBinder() || Shizuku.isPreV11()) return false
        return try {
            if (Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED) {
                true
            } else {
                Shizuku.requestPermission(requestCode)
                true
            }
        } catch (e: LinkageError) {
            throw e
        } catch (_: IllegalStateException) {
            false
        } catch (_: RuntimeException) {
            false
        }
    }

    override fun resolveLaunchComponent(packageName: String): ResolvedComponentTarget? {
        val launchIntent = try {
            packageManager.getLaunchIntentForPackage(packageName)
        } catch (_: RuntimeException) {
            null
        } ?: return null
        val component = launchIntent.component ?: return null
        val className = component.className.trim()
        if (className.isEmpty()) return null
        return ResolvedComponentTarget(
            packageName = component.packageName,
            activityClassName = className,
        )
    }
}

/**
 * Level-1 Binder adapter routing system service calls through [ShizukuBinderWrapper].
 * Reflection lookups/signature mismatches and InvocationTargetException unwrapping are uniform
 * across all four operations so hidden-API restrictions trigger clean Level-2 shell fallback,
 * while genuine DeadObjectException / SecurityException / LinkageError reach the Circuit Breaker.
 */
class AndroidShizukuBinderAdapter : ShizukuBinderPort {

    override fun startActivityPrivileged(
        target: ResolvedComponentTarget,
        adjacent: Boolean,
    ): Int = runBinderReflective("startActivityPrivileged") {
        val rawBinder = getRequiredSystemBinder("activity_task", "activity", "startActivityPrivileged")
        val stubClass = Class.forName("android.app.IActivityTaskManager\$Stub")
        val asInterface = stubClass.getMethod("asInterface", IBinder::class.java)
        val atm = asInterface.invoke(null, ShizukuBinderWrapper(rawBinder))
            ?: throw ShizukuHiddenApiRestrictedException("IActivityTaskManager.asInterface returned null")

        val callingPkg = if (Shizuku.getUid() == 0) {
            ShizukuController.ANDROID_FRAMEWORK_PACKAGE
        } else {
            SHELL_CALLING_PACKAGE
        }
        val flags = if (adjacent) {
            ShizukuController.ADJACENT_LAUNCH_FLAGS
        } else {
            ShizukuController.LAUNCH_FLAGS
        }
        val intent = Intent(Intent.ACTION_MAIN).apply {
            addCategory(Intent.CATEGORY_LAUNCHER)
            component = ComponentName(target.packageName, target.activityClassName)
            setFlags(flags)
        }

        val appThreadClass = Class.forName("android.app.IApplicationThread")
        val profilerInfoClass = Class.forName("android.app.ProfilerInfo")
        val startActivityMethod = atm.javaClass.getMethod(
            "startActivity",
            appThreadClass,
            String::class.java,
            String::class.java,
            Intent::class.java,
            String::class.java,
            IBinder::class.java,
            String::class.java,
            Int::class.javaPrimitiveType,
            Int::class.javaPrimitiveType,
            profilerInfoClass,
            Bundle::class.java,
        )
        val res = startActivityMethod.invoke(
            atm,
            null,
            callingPkg,
            null,
            intent,
            null,
            null,
            null,
            0,
            0,
            null,
            null,
        )
        (res as? Int) ?: 0
    }

    override fun getRunningTasks(maxTasks: Int): List<ObservedRunningTask> =
        runBinderReflective("getRunningTasks") {
            val rawBinder = getRequiredSystemBinder("activity_task", "activity", "getRunningTasks")
            val stubClass = runCatching {
                Class.forName("android.app.IActivityTaskManager\$Stub")
            }.getOrElse {
                Class.forName("android.app.IActivityManager\$Stub")
            }
            val asInterface = stubClass.getMethod("asInterface", IBinder::class.java)
            val service = asInterface.invoke(null, ShizukuBinderWrapper(rawBinder))
                ?: throw ShizukuHiddenApiRestrictedException("Task service asInterface returned null")

            val rawList: Any? = invokeGetTasksReflectively(service, maxTasks.coerceAtLeast(1))
            val items = rawList as? List<*> ?: return@runBinderReflective emptyList()
            val observed = ArrayList<ObservedRunningTask>(items.size)
            for (entry in items) {
                val info = entry as? ActivityManager.RunningTaskInfo ?: continue
                val tid = info.taskId
                if (tid < 0) continue
                val pkg = info.topActivity?.packageName?.trim()?.takeIf { it.isNotEmpty() }
                    ?: info.baseActivity?.packageName?.trim()?.takeIf { it.isNotEmpty() }
                    ?: continue
                if (!PackageTokenValidator.isValidPackageName(pkg)) continue
                observed += ObservedRunningTask(
                    taskId = tid,
                    packageName = pkg,
                    isVisible = readTaskIsVisibleSafely(info),
                )
            }
            observed
        }

    override fun forceStopPackage(packageName: String): Boolean =
        runBinderReflective("forceStopPackage") {
            val rawBinder = SystemServiceHelper.getSystemService("activity")
                ?: if (!Shizuku.pingBinder()) {
                    throw ShizukuDeadBinderException("activity binder unavailable for forceStopPackage")
                } else {
                    throw ShizukuHiddenApiRestrictedException("activity service binder unavailable")
                }
            val stubClass = Class.forName("android.app.IActivityManager\$Stub")
            val asInterface = stubClass.getMethod("asInterface", IBinder::class.java)
            val am = asInterface.invoke(null, ShizukuBinderWrapper(rawBinder))
                ?: throw ShizukuHiddenApiRestrictedException("IActivityManager.asInterface returned null")
            val method = am.javaClass.getMethod(
                "forceStopPackage",
                String::class.java,
                Int::class.javaPrimitiveType,
            )
            val userId = Process.myUid() / PER_USER_UID_RANGE
            method.invoke(am, packageName, userId)
            true
        }

    override fun removeTask(taskId: Int): Boolean =
        runBinderReflective("removeTask") {
            val atmBinder = SystemServiceHelper.getSystemService("activity_task")
            if (atmBinder != null) {
                try {
                    val stubClass = Class.forName("android.app.IActivityTaskManager\$Stub")
                    val asInterface = stubClass.getMethod("asInterface", IBinder::class.java)
                    val atm = asInterface.invoke(null, ShizukuBinderWrapper(atmBinder))
                        ?: throw ShizukuHiddenApiRestrictedException("IActivityTaskManager.asInterface returned null")
                    val method = atm.javaClass.getMethod("removeTask", Int::class.javaPrimitiveType)
                    val result = method.invoke(atm, taskId)
                    return@runBinderReflective (result as? Boolean) ?: true
                } catch (_: ClassNotFoundException) {
                    // Fall through to IActivityManager on older/vendor layouts.
                } catch (_: NoSuchMethodException) {
                    // Fall through to IActivityManager on older/vendor layouts.
                }
            }
            val amBinder = SystemServiceHelper.getSystemService("activity")
                ?: if (!Shizuku.pingBinder()) {
                    throw ShizukuDeadBinderException("binder unavailable for removeTask")
                } else {
                    throw ShizukuHiddenApiRestrictedException("activity service binder unavailable")
                }
            val stubClass = Class.forName("android.app.IActivityManager\$Stub")
            val asInterface = stubClass.getMethod("asInterface", IBinder::class.java)
            val am = asInterface.invoke(null, ShizukuBinderWrapper(amBinder))
                ?: throw ShizukuHiddenApiRestrictedException("IActivityManager.asInterface returned null")
            val method = am.javaClass.getMethod("removeTask", Int::class.javaPrimitiveType)
            val result = method.invoke(am, taskId)
            (result as? Boolean) ?: true
        }

    private fun getRequiredSystemBinder(
        primaryService: String,
        fallbackService: String,
        opName: String,
    ): IBinder {
        return SystemServiceHelper.getSystemService(primaryService)
            ?: SystemServiceHelper.getSystemService(fallbackService)
            ?: if (!Shizuku.pingBinder()) {
                throw ShizukuDeadBinderException("$opName binder unavailable")
            } else {
                throw ShizukuHiddenApiRestrictedException("$opName system service unavailable")
            }
    }

    private fun invokeGetTasksReflectively(
        service: Any,
        maxTasks: Int,
    ): Any? {
        val intType = Int::class.javaPrimitiveType
        val boolType = Boolean::class.javaPrimitiveType
        val clazz = service.javaClass

        runCatching {
            clazz.getMethod("getTasks", intType, boolType, boolType, intType)
        }.getOrNull()?.let { method ->
            return method.invoke(service, maxTasks, false, false, 0)
        }

        runCatching {
            clazz.getMethod("getTasks", intType, boolType, boolType)
        }.getOrNull()?.let { method ->
            return method.invoke(service, maxTasks, false, false)
        }

        val oneArg = clazz.getMethod("getTasks", intType)
        return oneArg.invoke(service, maxTasks)
    }

    private fun readTaskIsVisibleSafely(info: ActivityManager.RunningTaskInfo): Boolean {
        return try {
            val field = info.javaClass.getField("isVisible")
            field.getBoolean(info)
        } catch (_: Throwable) {
            true
        }
    }

    private inline fun <T> runBinderReflective(
        opName: String,
        block: () -> T,
    ): T = try {
        block()
    } catch (e: InvocationTargetException) {
        throw (e.targetException ?: e.cause ?: e)
    } catch (e: ClassNotFoundException) {
        throw ShizukuHiddenApiRestrictedException("$opName hidden class blocked", e)
    } catch (e: NoSuchMethodException) {
        throw ShizukuHiddenApiRestrictedException("$opName hidden method blocked", e)
    } catch (e: IllegalAccessException) {
        throw ShizukuHiddenApiRestrictedException("$opName hidden member access blocked", e)
    } catch (e: NoSuchFieldException) {
        throw ShizukuHiddenApiRestrictedException("$opName hidden field missing", e)
    } catch (e: IllegalArgumentException) {
        throw ShizukuHiddenApiRestrictedException("$opName reflective signature mismatch", e)
    }

    companion object {
        private const val SHELL_CALLING_PACKAGE = "com.android.shell"
        private const val PER_USER_UID_RANGE = 100_000
    }
}

/**
 * Level-2 pure-argv command adapter wrapping private static `Shizuku.newProcess` via reflection.
 * Never uses `sh -c`, bounds stdout/stderr buffers, and closes all streams plus destroys the
 * process in `finally`.
 */
class AndroidShizukuShellAdapter : ShizukuShellPort {
    private val methodLock = Any()

    @Volatile
    private var cachedNewProcessMethod: Method? = null

    override fun executeCommand(
        argv: List<String>,
        timeoutMs: Long,
    ): ShellCommandResult {
        require(argv.isNotEmpty()) { "argv must not be empty" }
        val newProcessMethod = resolveNewProcessMethod()
        val commandArray = argv.toTypedArray()
        val process: java.lang.Process = try {
            newProcessMethod.invoke(null, commandArray, null, null) as? java.lang.Process
                ?: throw ShizukuRemoteExecutionException("Shizuku.newProcess returned null")
        } catch (e: InvocationTargetException) {
            throw (e.targetException ?: e.cause ?: e)
        }

        val outBuf = StringBuffer()
        val errBuf = StringBuffer()
        try {
            closeQuietly(process.outputStream)
            val outThread = startDrainThread("switchr-shz-out", process.inputStream, outBuf)
            val errThread = startDrainThread("switchr-shz-err", process.errorStream, errBuf)
            val finished = process.waitFor(timeoutMs.coerceAtLeast(1L), TimeUnit.MILLISECONDS)
            if (!finished) {
                if (process.isAlive) {
                    process.destroyForcibly()
                }
                outThread.join(STREAM_JOIN_WAIT_MS)
                errThread.join(STREAM_JOIN_WAIT_MS)
                return ShellCommandResult(
                    exitCode = -1,
                    stdout = outBuf.toString(),
                    stderr = errBuf.toString(),
                    timedOut = true,
                )
            }
            outThread.join(STREAM_JOIN_WAIT_MS)
            errThread.join(STREAM_JOIN_WAIT_MS)
            return ShellCommandResult(
                exitCode = process.exitValue(),
                stdout = outBuf.toString(),
                stderr = errBuf.toString(),
                timedOut = false,
            )
        } finally {
            closeQuietly(process.outputStream)
            closeQuietly(process.inputStream)
            closeQuietly(process.errorStream)
            if (process.isAlive) {
                process.destroyForcibly()
            }
        }
    }

    private fun resolveNewProcessMethod(): Method {
        cachedNewProcessMethod?.let { return it }
        return synchronized(methodLock) {
            cachedNewProcessMethod?.let { return it }
            val method = Shizuku::class.java.getDeclaredMethod(
                "newProcess",
                Array<String>::class.java,
                Array<String>::class.java,
                String::class.java,
            )
            method.isAccessible = true
            cachedNewProcessMethod = method
            method
        }
    }

    private fun startDrainThread(
        threadName: String,
        stream: InputStream,
        target: StringBuffer,
    ): Thread {
        val thread = Thread(
            {
                var totalAppended = 0
                val buffer = CharArray(1024)
                try {
                    BufferedReader(InputStreamReader(stream, StandardCharsets.UTF_8)).use { reader ->
                        while (true) {
                            val read = reader.read(buffer)
                            if (read < 0) break
                            val remaining = MAX_SHELL_OUTPUT_CHARS - totalAppended
                            if (remaining > 0) {
                                val count = minOf(read, remaining)
                                target.append(buffer, 0, count)
                                totalAppended += count
                            }
                        }
                    }
                } catch (_: Throwable) {
                    // Process destroyed or stream closed.
                }
            },
            threadName,
        )
        thread.isDaemon = true
        thread.start()
        return thread
    }

    private fun closeQuietly(closeable: Closeable?) {
        if (closeable == null) return
        try {
            closeable.close()
        } catch (_: Throwable) {
            // Ignore stream close failures during teardown.
        }
    }

    companion object {
        private const val MAX_SHELL_OUTPUT_CHARS = 16_384
        private const val STREAM_JOIN_WAIT_MS = 250L
    }
}

/**
 * Process-wide singleton providing the DataStore-backed [PrivilegedConfigRepository],
 * [ShizukuController], and idempotent Shizuku binder/permission listeners.
 * Publishes state unidirectionally to [SwitchrAccessibilityService.switcherRuntimeHub] without
 * retaining Context, Repository, or Controller references inside the service companion.
 */
object SwitchrPrivilegedStoreProvider {
    private const val TAG = "SwitchrPrivilegedStore"
    private const val DATASTORE_DIR = "datastore"
    private const val DATASTORE_FILE_NAME = "switchr_privileged.preferences_pb"

    private val repoScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val listenersRegistered = AtomicBoolean(false)

    @Volatile
    private var sharedDataStore: DataStore<Preferences>? = null

    @Volatile
    private var sharedController: ShizukuController? = null

    @Volatile
    private var sharedRepository: PrivilegedConfigRepository? = null

    @Volatile
    private var lastPublishedCapability: PrivilegedCapabilityState = PrivilegedCapabilityState.StandardOnly

    private val binderReceivedListener = Shizuku.OnBinderReceivedListener {
        repoScope.launch {
            sharedController?.onBinderReceived()
        }
    }

    private val binderDeadListener = Shizuku.OnBinderDeadListener {
        repoScope.launch {
            sharedController?.onBinderDead()
        }
    }

    private val permissionResultListener =
        Shizuku.OnRequestPermissionResultListener { requestCode, grantResult ->
            if (requestCode == ShizukuController.DEFAULT_PERMISSION_REQUEST_CODE) {
                val granted = grantResult == PackageManager.PERMISSION_GRANTED
                repoScope.launch {
                    sharedController?.onPermissionResult(granted)
                }
            }
        }

    fun getOrCreateController(context: Context): ShizukuController {
        sharedController?.let { return it }
        synchronized(this) {
            sharedController?.let { return it }
            ensureInitializedLocked(context)
            return sharedController!!
        }
    }

    fun getOrCreateRepository(context: Context): PrivilegedConfigRepository {
        sharedRepository?.let { return it }
        synchronized(this) {
            sharedRepository?.let { return it }
            ensureInitializedLocked(context)
            return sharedRepository!!
        }
    }

    suspend fun hydrateAndRefresh(context: Context): ShizukuDiagnosticsSnapshot {
        val controller = getOrCreateController(context)
        val repository = getOrCreateRepository(context)
        repository.hydrate()
        controller.refreshStatus()
        return controller.diagnosticsSnapshot
    }

    private fun ensureInitializedLocked(context: Context) {
        val appContext = context.applicationContext ?: context
        val ownPackage = runCatching { appContext.packageName }.getOrDefault("com.switchr.app")
        val dataStoreFile = File(File(appContext.filesDir, DATASTORE_DIR), DATASTORE_FILE_NAME)
        val dataStore = sharedDataStore ?: createFileBackedPrivilegedDataStore(
            file = dataStoreFile,
            scope = repoScope,
        ).also { sharedDataStore = it }

        val homeResolver = AndroidHomePackageResolver(appContext, ownPackage)
        val controller = ShizukuController(
            standardFallback = StandardController(appContext),
            gateway = AndroidShizukuRuntimeGateway(appContext),
            binderPort = AndroidShizukuBinderAdapter(),
            shellPort = AndroidShizukuShellAdapter(),
            clock = PrivilegedClock { SystemClock.uptimeMillis() },
            ownPackageName = ownPackage,
            homePackagesProvider = { homeResolver.queryHomePackages() },
            onDiagnosticsPublished = { snapshot ->
                SwitchrAccessibilityService.switcherRuntimeHub.publishShizukuDiagnostics(snapshot)
            },
            onCapabilityChanged = { capability ->
                SwitchrAccessibilityService.switcherRuntimeHub.publishPrivilegedCapability(capability)
                val previous = lastPublishedCapability
                lastPublishedCapability = capability
                if (capability !is PrivilegedCapabilityState.ShizukuReady &&
                    previous is PrivilegedCapabilityState.ShizukuReady
                ) {
                    val mruEngine = SwitchrMruStoreProvider.peekEngineOrNull()
                    if (mruEngine != null) {
                        repoScope.launch {
                            runCatching {
                                mruEngine.updateRunningTasksSnapshot(emptySet(), emptyMap())
                            }
                        }
                    }
                }
            },
            onErrorLogger = { message, error ->
                Log.e(TAG, message, error)
            },
        )

        val repository = PrivilegedConfigRepository(
            persistence = DataStorePrivilegedConfigPersistence(dataStore),
            ioDispatcher = Dispatchers.IO,
            onConfigApplied = { config ->
                controller.setOptInEnabled(config.shizukuEnabled)
            },
            onPersistenceHealthChanged = { hydrated, degraded ->
                controller.updatePersistenceHealth(
                    isHydrated = hydrated,
                    isPersistenceDegraded = degraded,
                )
            },
            onErrorLogger = { message, error ->
                Log.e(TAG, message, error)
            },
        )

        sharedController = controller
        sharedRepository = repository
        registerShizukuListenersOnce()
    }

    private fun registerShizukuListenersOnce() {
        if (listenersRegistered.compareAndSet(false, true)) {
            runCatching {
                Shizuku.addBinderReceivedListenerSticky(binderReceivedListener)
                Shizuku.addBinderDeadListener(binderDeadListener)
                Shizuku.addRequestPermissionResultListener(permissionResultListener)
            }.onFailure { error ->
                listenersRegistered.set(false)
                Log.e(TAG, "Failed registering Shizuku binder/permission listeners", error)
            }
        }
    }
}
