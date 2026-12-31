package com.switchr.app.privileged

import android.app.ActivityManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.LauncherApps
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import androidx.datastore.core.DataStore
import androidx.datastore.core.handlers.ReplaceFileCorruptionHandler
import androidx.datastore.preferences.core.MutablePreferences
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import com.switchr.app.model.AppProfileKey
import com.switchr.app.model.HostedAppIdentityResolver
import com.switchr.app.model.WebApkIdentityResolver
import com.switchr.app.mru.AndroidHomePackageResolver
import com.switchr.app.mru.AndroidUserHandleBridge
import com.switchr.app.mru.SwitchrMruStoreProvider
import com.switchr.app.service.SwitchrAccessibilityService
import java.io.BufferedReader
import java.io.File
import java.io.InputStream
import java.io.InputStreamReader
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method
import java.nio.charset.StandardCharsets
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import rikka.shizuku.Shizuku
import rikka.shizuku.ShizukuBinderWrapper
import rikka.shizuku.ShizukuRemoteProcess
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

    override fun resolveLaunchComponent(packageName: String): ResolvedComponentTarget? =
        resolveLaunchComponent(
            packageName = packageName,
            userId = AndroidUserHandleBridge.myUserId(),
            preferredActivityName = null,
        )

    override fun resolveLaunchComponent(
        packageName: String,
        userId: Int,
        preferredActivityName: String?,
    ): ResolvedComponentTarget? {
        if (userId < 0) return null
        val myUserId = AndroidUserHandleBridge.myUserId()
        val userHandle = AndroidUserHandleBridge.findUserHandle(appContext, userId)
        val launcherApps = runCatching {
            appContext.getSystemService(LauncherApps::class.java)
        }.getOrNull()
        if (userHandle != null && launcherApps != null) {
            val activities = runCatching {
                launcherApps.getActivityList(packageName, userHandle)
            }.getOrNull().orEmpty()
            val chosenIndex = HostedAppIdentityResolver.selectPreferredLauncherIndex(
                packageName = packageName,
                candidateClassNames = activities.map { it.componentName.className },
                preferredActivityName = preferredActivityName,
            )
            val chosen = activities.getOrNull(chosenIndex)
            if (chosen != null) {
                val component = chosen.componentName
                val className = component.className.trim()
                if (className.isNotEmpty()) {
                    return ResolvedComponentTarget(
                        packageName = component.packageName,
                        activityClassName = className,
                        userId = userId,
                    )
                }
            }
        }
        if (userId != myUserId) {
            return null
        }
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
            userId = userId,
        )
    }
}

/**
 * Level-1 Binder adapter routing system service calls through [ShizukuBinderWrapper].
 * Reflection lookups/signature mismatches and InvocationTargetException unwrapping are uniform
 * across all four operations so hidden-API restrictions trigger clean Level-2 shell fallback,
 * while genuine DeadObjectException / SecurityException / LinkageError reach the Circuit Breaker.
 */
class AndroidShizukuBinderAdapter(
    private val isHostedStubInstalled: (packageName: String, userId: Int) -> Boolean = { _, _ -> false },
) : ShizukuBinderPort {

    override fun startActivityPrivileged(
        target: ResolvedComponentTarget,
        adjacent: Boolean,
    ): Int = startActivityPrivileged(
        target = target,
        adjacent = adjacent,
        transitionMode = AppLaunchTransitionMode.SYSTEM_DEFAULT,
    )

    override fun startActivityPrivileged(
        target: ResolvedComponentTarget,
        adjacent: Boolean,
        transitionMode: AppLaunchTransitionMode,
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
        val baseFlags = if (adjacent) {
            ShizukuController.ADJACENT_LAUNCH_FLAGS
        } else {
            ShizukuController.LAUNCH_FLAGS
        }
        val flags = if (transitionMode == AppLaunchTransitionMode.INSTANT_NONE) {
            baseFlags or ShizukuController.NO_ANIMATION_FLAG
        } else {
            baseFlags
        }
        val intent = Intent(Intent.ACTION_MAIN).apply {
            addCategory(Intent.CATEGORY_LAUNCHER)
            component = ComponentName(target.packageName, target.activityClassName)
            setFlags(flags)
        }

        val appThreadClass = Class.forName("android.app.IApplicationThread")
        val profilerInfoClass = Class.forName("android.app.ProfilerInfo")
        val myUserId = AndroidUserHandleBridge.myUserId()
        if (target.userId == myUserId) {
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
        } else {
            val startActivityAsUserMethod = atm.javaClass.getMethod(
                "startActivityAsUser",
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
                Int::class.javaPrimitiveType,
            )

            val res = startActivityAsUserMethod.invoke(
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
                target.userId,
            )
            (res as? Int) ?: 0
        }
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
                val baseIntentComp = info.baseIntent?.component
                val baseIntentPkg = baseIntentComp?.packageName?.trim()
                val baseIntentCls = baseIntentComp?.className?.trim()
                val baseActComp = info.baseActivity
                val baseActPkg = baseActComp?.packageName?.trim()
                val baseActCls = baseActComp?.className?.trim()
                val origComp = info.origActivity
                val origPkg = origComp?.packageName?.trim()
                val origCls = origComp?.className?.trim()
                val rawAffinity = readTaskAffinitySafely(info)
                val affinityWebApk = WebApkIdentityResolver.extractWebApkPackageFromAffinity(rawAffinity)
                val topComp = info.topActivity
                val topPkg = topComp?.packageName?.trim()
                val topCls = topComp?.className?.trim()
                val uid = readTaskUserIdSafely(info)
                val topIsWebApkHost = WebApkIdentityResolver.isWebApkHostActivityClass(topCls)

                val webApkPkg = listOfNotNull(
                    baseIntentPkg?.takeIf { WebApkIdentityResolver.isWebApkPackage(it) },
                    baseActPkg?.takeIf { WebApkIdentityResolver.isWebApkPackage(it) },
                    origPkg?.takeIf { WebApkIdentityResolver.isWebApkPackage(it) },
                    affinityWebApk,
                ).firstOrNull()

                val pkg: String
                val topIsHostedStub: Boolean
                val topIsExplicitHostOwn: Boolean
                if (webApkPkg != null) {
                    pkg = webApkPkg
                    topIsHostedStub = false
                    topIsExplicitHostOwn = false
                } else {
                    val taskBasePkg = listOfNotNull(
                        baseIntentPkg?.takeIf { it.isNotEmpty() },
                        baseActPkg?.takeIf { it.isNotEmpty() },
                        origPkg?.takeIf { it.isNotEmpty() },
                    ).firstOrNull()
                    if (!HostedAppIdentityResolver.isHostOrStubTaskBaseEligible(taskBasePkg)) {
                        pkg = if (HostedAppIdentityResolver.isKnownHostPackage(topPkg) ||
                            HostedAppIdentityResolver.isKnownStubPackage(topPkg)
                        ) {
                            taskBasePkg!!
                        } else {
                            topPkg?.takeIf { it.isNotEmpty() } ?: taskBasePkg!!
                        }
                        topIsHostedStub = false
                        topIsExplicitHostOwn = false
                    } else if (HostedAppIdentityResolver.isExplicitHostOwnActivityClass(topPkg, topCls)) {
                        pkg = topPkg!!
                        topIsHostedStub = false
                        topIsExplicitHostOwn = true
                    } else {
                        val stubCandidates = listOfNotNull(
                            topPkg?.takeIf { HostedAppIdentityResolver.isKnownStubPackage(it) },
                            HostedAppIdentityResolver.resolveHostedStubFromComponent(topPkg, topCls),
                            origPkg?.takeIf { HostedAppIdentityResolver.isKnownStubPackage(it) },
                            baseIntentPkg?.takeIf { HostedAppIdentityResolver.isKnownStubPackage(it) },
                            baseActPkg?.takeIf { HostedAppIdentityResolver.isKnownStubPackage(it) },
                            HostedAppIdentityResolver.extractStubPackageFromAffinity(rawAffinity),
                            HostedAppIdentityResolver.resolveHostedStubFromComponent(origPkg, origCls),
                            HostedAppIdentityResolver.resolveHostedStubFromComponent(baseActPkg, baseActCls),
                            HostedAppIdentityResolver.resolveHostedStubFromComponent(baseIntentPkg, baseIntentCls),
                        )
                        val matchedStub = stubCandidates.firstOrNull { cand ->
                            PackageTokenValidator.isValidPackageName(cand) && isHostedStubInstalled(cand, uid)
                        }
                        if (matchedStub != null) {
                            pkg = matchedStub
                            topIsHostedStub = true
                            topIsExplicitHostOwn = false
                        } else {
                            pkg = topPkg?.takeIf {
                                it.isNotEmpty() && !HostedAppIdentityResolver.isKnownStubPackage(it)
                            }
                                ?: baseActPkg?.takeIf {
                                    it.isNotEmpty() && !HostedAppIdentityResolver.isKnownStubPackage(it)
                                }
                                ?: baseIntentPkg?.takeIf {
                                    it.isNotEmpty() && !HostedAppIdentityResolver.isKnownStubPackage(it)
                                }
                                ?: HostedAppIdentityResolver.hostPackageForStub(
                                    topPkg ?: baseActPkg ?: baseIntentPkg,
                                )
                                ?: topPkg?.takeIf { it.isNotEmpty() }
                                ?: baseActPkg?.takeIf { it.isNotEmpty() }
                                ?: baseIntentPkg?.takeIf { it.isNotEmpty() }
                                ?: continue
                            topIsHostedStub = false
                            topIsExplicitHostOwn = false
                        }
                    }
                }
                if (!PackageTokenValidator.isValidPackageName(pkg)) continue
                observed += ObservedRunningTask(
                    taskId = tid,
                    packageName = pkg,
                    isVisible = readTaskIsVisibleSafely(info),
                    userId = uid,
                    topActivityIsWebApkHost = topIsWebApkHost,
                    topActivityIsHostedStub = topIsHostedStub,
                    topActivityIsExplicitHostOwn = topIsExplicitHostOwn,
                )
            }
            observed
        }

    override fun forceStopPackage(packageName: String): Boolean =
        forceStopPackage(packageName, AndroidUserHandleBridge.myUserId())

    override fun forceStopPackage(packageName: String, userId: Int): Boolean =
        runBinderReflective("forceStopPackage") {
            val safeUserId = userId.coerceAtLeast(AppProfileKey.PERSONAL_USER_ID)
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
            method.invoke(am, packageName, safeUserId)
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
            runCatching {
                info.javaClass.getMethod("isVisible").invoke(info) as? Boolean
            }.getOrNull() ?: true
        }
    }

    private fun readTaskUserIdSafely(info: ActivityManager.RunningTaskInfo): Int {
        runCatching {
            val field = info.javaClass.getField("userId")
            val uid = field.getInt(info)
            if (uid >= 0) return uid
        }
        runCatching {
            val method = info.javaClass.getMethod("getUserId")
            val uid = (method.invoke(info) as? Int) ?: -1
            if (uid >= 0) return uid
        }
        runCatching {
            val field = info.javaClass.getField("effectiveUid")
            val effUid = field.getInt(info)
            if (effUid >= 0) return effUid / PER_USER_UID_RANGE
        }
        TASK_INFO_USER_ID_REGEX.find(info.toString())
            ?.groupValues?.getOrNull(1)?.toIntOrNull()
            ?.takeIf { it >= 0 }
            ?.let { return it }
        return AppProfileKey.PERSONAL_USER_ID
    }

    private fun readTaskAffinitySafely(info: ActivityManager.RunningTaskInfo): String? {
        runCatching {
            val field = info.javaClass.getField("rootAffinity")
            val value = field.get(info) as? String
            if (!value.isNullOrBlank()) return value
        }
        runCatching {
            val field = info.javaClass.getField("affinity")
            val value = field.get(info) as? String
            if (!value.isNullOrBlank()) return value
        }
        return null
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
        private val TASK_INFO_USER_ID_REGEX = Regex("""\b(?:U|userId)=(\d+)\b""")
    }
}

/**
 * Pure-process runner managing [java.lang.Process] and [ShizukuRemoteProcess] lifecycles safely.
 *
 * Avoids timed `waitFor` and default process-liveness checks on [java.lang.Process] because
 * [ShizukuRemoteProcess] (`dev.rikka.shizuku:api:13.1.5`) does not override either method, causing
 * JDK/ART base implementations to treat `IllegalArgumentException("process hasn't exited")` from
 * Binder `exitValue()` as a fatal error.
 */
internal object ShizukuProcessRunner {
    internal const val MAX_SHELL_OUTPUT_CHARS = 65_536
    private const val STREAM_JOIN_WAIT_MS = 250L

    private data class ProcessWaitOutcome(
        val finished: Boolean,
        val capturedExitCode: Int?,
    )

    fun executeManagedProcess(
        process: java.lang.Process,
        timeoutMs: Long,
    ): ShellCommandResult {
        val outBuf = StringBuffer()
        val errBuf = StringBuffer()
        try {
            runCatching { process.outputStream?.close() }
            val outThread = startDrainThread("switchr-shz-out", runCatching { process.inputStream }.getOrNull(), outBuf)
            val errThread = startDrainThread("switchr-shz-err", runCatching { process.errorStream }.getOrNull(), errBuf)
            val outcome = waitForProcessWithTimeout(process, timeoutMs)
            if (!outcome.finished) {
                destroyProcessSafely(process)
                joinDrainThreadQuietly(outThread)
                joinDrainThreadQuietly(errThread)
                return ShellCommandResult(
                    exitCode = -1,
                    stdout = outBuf.toString(),
                    stderr = errBuf.toString(),
                    timedOut = true,
                )
            }
            joinDrainThreadQuietly(outThread)
            joinDrainThreadQuietly(errThread)
            val exitCode = outcome.capturedExitCode
                ?: runCatching { process.exitValue() }
                    .getOrElse { runCatching { process.waitFor() }.getOrDefault(-1) }
            return ShellCommandResult(
                exitCode = exitCode,
                stdout = outBuf.toString(),
                stderr = errBuf.toString(),
                timedOut = false,
            )
        } finally {
            runCatching { process.outputStream?.close() }
            runCatching { process.inputStream?.close() }
            runCatching { process.errorStream?.close() }
            runCatching {
                if (isProcessAliveSafely(process)) {
                    destroyProcessSafely(process)
                }
            }
        }
    }

    private fun waitForProcessWithTimeout(
        process: java.lang.Process,
        timeoutMs: Long,
    ): ProcessWaitOutcome {
        val effectiveTimeoutMs = timeoutMs.coerceAtLeast(1L)
        if (process is ShizukuRemoteProcess) {
            try {
                val completed = process.waitForTimeout(effectiveTimeoutMs, TimeUnit.MILLISECONDS)
                return ProcessWaitOutcome(finished = completed, capturedExitCode = null)
            } catch (_: NoSuchMethodError) {
                // Fall through to daemon waiter thread if ShizukuRemoteProcess lacks waitForTimeout.
            } catch (_: UnsupportedOperationException) {
                // Fall through to daemon waiter thread.
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                return ProcessWaitOutcome(finished = false, capturedExitCode = null)
            }
        }

        val capturedCode = AtomicReference<Int?>(null)
        val waitFailure = AtomicReference<Throwable?>(null)
        val waitThread = Thread(
            {
                try {
                    capturedCode.set(process.waitFor())
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                } catch (t: Throwable) {
                    waitFailure.set(t)
                }
            },
            "switchr-shz-wait",
        ).apply {
            isDaemon = true
            start()
        }

        try {
            waitThread.join(effectiveTimeoutMs)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            waitThread.interrupt()
            return ProcessWaitOutcome(finished = false, capturedExitCode = null)
        }

        if (waitThread.isAlive) {
            waitThread.interrupt()
            return ProcessWaitOutcome(finished = false, capturedExitCode = null)
        }

        waitFailure.get()?.let { throw it }
        return ProcessWaitOutcome(finished = true, capturedExitCode = capturedCode.get())
    }

    internal fun isProcessAliveSafely(process: java.lang.Process): Boolean {
        if (process is ShizukuRemoteProcess) {
            try {
                return process.alive()
            } catch (_: Throwable) {
                // Fall through to exitValue check.
            }
        }
        return try {
            process.exitValue()
            false
        } catch (_: IllegalThreadStateException) {
            true
        } catch (_: IllegalArgumentException) {
            true
        } catch (_: Throwable) {
            false
        }
    }

    private fun destroyProcessSafely(process: java.lang.Process) {
        runCatching {
            process.destroyForcibly()
        }.onFailure {
            runCatching { process.destroy() }
        }
    }

    private fun joinDrainThreadQuietly(thread: Thread) {
        try {
            thread.join(STREAM_JOIN_WAIT_MS)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
    }

    private fun startDrainThread(
        threadName: String,
        stream: InputStream?,
        target: StringBuffer,
    ): Thread {
        val thread = Thread(
            {
                if (stream == null) return@Thread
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
}

/**
 * Level-2 pure-argv command adapter wrapping private static `Shizuku.newProcess` via reflection.
 * Never uses `sh -c`, bounds stdout/stderr buffers, and delegates safe process teardown to
 * [ShizukuProcessRunner].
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
        return ShizukuProcessRunner.executeManagedProcess(process, timeoutMs)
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
}

/**
 * Direct `Settings.Secure` adapter gated by permanent `WRITE_SECURE_SETTINGS` permission
 * and fail-closed allowlist validation via [ShizukuController.requireAllowedSecureSettingKey].
 */
class AndroidSecureSettingsAdapter(
    context: Context,
) : SecureSettingsPort {
    private val appContext: Context = context.applicationContext ?: context

    override fun isWriteSecureSettingsGranted(): Boolean = try {
        appContext.checkSelfPermission(android.Manifest.permission.WRITE_SECURE_SETTINGS) ==
            PackageManager.PERMISSION_GRANTED
    } catch (_: RuntimeException) {
        false
    }

    override fun getSecureString(key: String): String? {
        val safeKey = ShizukuController.requireAllowedSecureSettingKey(key)
        return Settings.Secure.getString(appContext.contentResolver, safeKey)
    }

    override fun putSecureString(key: String, value: String): Boolean {
        val safeKey = ShizukuController.requireAllowedSecureSettingKey(key)
        require(value == ShizukuController.SETTING_BACK_GESTURE_DISABLED_VALUE) {
            "Disallowed secure setting value"
        }
        return Settings.Secure.putString(appContext.contentResolver, safeKey, value)
    }

    override fun deleteSecureSetting(key: String): Boolean {
        val safeKey = ShizukuController.requireAllowedSecureSettingKey(key)
        val resolver = appContext.contentResolver
        try {
            resolver.delete(Settings.Secure.getUriFor(safeKey), null, null)
        } catch (e: SecurityException) {
            throw e
        } catch (_: IllegalArgumentException) {
            // Fall through to null write fallback on OEM ROMs rejecting direct delete.
        } catch (_: UnsupportedOperationException) {
            // Fall through to null write fallback on OEM ROMs rejecting direct delete.
        }
        if (Settings.Secure.getString(resolver, safeKey) == null) {
            return true
        }
        Settings.Secure.putString(resolver, safeKey, null)
        return Settings.Secure.getString(resolver, safeKey) == null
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
            val ctrl = sharedController ?: return@launch
            ctrl.onBinderReceived()
            if (ctrl.isSystemBackControlAvailable) {
                runCatching { ctrl.querySystemBackGestureState() }
            }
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
                    val ctrl = sharedController ?: return@launch
                    ctrl.onPermissionResult(granted)
                    if (ctrl.isSystemBackControlAvailable) {
                        runCatching { ctrl.querySystemBackGestureState() }
                    }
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
        if (controller.isSystemBackControlAvailable) {
            runCatching { controller.querySystemBackGestureState() }
        }
        return controller.diagnosticsSnapshot
    }

    fun restoreSystemBackBestEffortAsync() {
        repoScope.launch {
            val ctrl = sharedController ?: return@launch
            if (!SwitchrAccessibilityService.connectionState.value.isConnected &&
                ctrl.isSystemBackControlAvailable &&
                ctrl.shouldAutoRestoreSystemBack()
            ) {
                runCatching { ctrl.restoreSystemBackGesture() }
            }
        }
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
        val runtimeGateway = AndroidShizukuRuntimeGateway(appContext)
        val isHostedStubInstalled: (String, Int) -> Boolean = { stubPkg, uid ->
            val mruSnap = SwitchrMruStoreProvider.peekEngineOrNull()?.state?.value
            if (mruSnap != null &&
                mruSnap.isHydrated &&
                !mruSnap.isPersistenceDegraded &&
                mruSnap.launchableApps.isNotEmpty()
            ) {
                mruSnap.launchableApps.any { it.packageName == stubPkg && it.userId == uid }
            } else {
                runtimeGateway.resolveLaunchComponent(stubPkg, uid, null) != null
            }
        }
        val controller = ShizukuController(
            standardFallback = StandardController(appContext),
            gateway = runtimeGateway,
            binderPort = AndroidShizukuBinderAdapter(isHostedStubInstalled = isHostedStubInstalled),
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
                                mruEngine.updateRunningTasksSnapshotByApp(emptySet(), emptyMap())
                            }
                        }
                    }
                }
            },
            onErrorLogger = { message, error ->
                Log.e(TAG, message, error)
            },
            sleeper = PrivilegedSleeper { ms -> if (ms > 0L) Thread.sleep(ms) },
            isHostedStubInstalled = isHostedStubInstalled,
            secureSettingsPort = AndroidSecureSettingsAdapter(appContext),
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
