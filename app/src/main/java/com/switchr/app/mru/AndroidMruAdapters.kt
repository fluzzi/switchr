package com.switchr.app.mru

import android.accessibilityservice.AccessibilityService
import android.app.AppOpsManager
import android.app.usage.UsageEvents
import android.app.usage.UsageStatsManager
import android.content.Context
import android.content.Intent
import android.content.pm.LauncherApps
import android.content.pm.PackageManager
import android.os.Build
import android.os.Parcel
import android.os.Process
import android.os.UserHandle
import android.os.UserManager
import android.provider.Settings
import android.util.Log
import android.view.inputmethod.InputMethodManager
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import com.switchr.app.model.AppProfileKey
import com.switchr.app.model.HostedAppIdentityResolver
import com.switchr.app.service.SwitchrAccessibilityService
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob

/**
 * Process-wide singleton providing the single DataStore instance and [MruEngine].
 * Intentionally holds zero subscriptions on [SwitchrAccessibilityService.mruRuntimeHub] command flows
 * so the service companion graph never retains Context or MruEngine references.
 */
object SwitchrMruStoreProvider {
    private const val TAG = "SwitchrMruStore"
    private const val DATASTORE_DIR = "datastore"
    private const val DATASTORE_FILE_NAME = "switchr_mru.preferences_pb"

    private val engineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @Volatile
    private var sharedDataStore: DataStore<Preferences>? = null

    @Volatile
    private var sharedEngine: MruEngine? = null

    fun peekEngineOrNull(): MruEngine? = sharedEngine

    fun getOrCreateEngine(context: Context): MruEngine {
        sharedEngine?.let { return it }
        return synchronized(this) {
            sharedEngine?.let { return it }
            val appContext = context.applicationContext
            val ownPackage = runCatching { appContext.packageName }.getOrDefault(MruEngine.DEFAULT_OWN_PACKAGE_NAME)
            val dataStoreFile = File(File(appContext.filesDir, DATASTORE_DIR), DATASTORE_FILE_NAME)
            val dataStore = sharedDataStore ?: createFileBackedMruDataStore(
                file = dataStoreFile,
                scope = engineScope,
            ).also { sharedDataStore = it }

            val homeResolver = AndroidHomePackageResolver(appContext, ownPackage)
            val engine = MruEngine(
                ownPackageName = ownPackage,
                catalog = AndroidLaunchableAppCatalog(appContext, homeResolver, ownPackage),
                imeResolver = AndroidImePackageResolver(appContext),
                usageStatsGateway = AndroidUsageStatsGateway(appContext),
                persistence = DataStoreMruPersistence(dataStore),
                homeResolver = homeResolver,
                clock = MruClock { System.currentTimeMillis() },
                engineScope = engineScope,
                onSnapshotPublished = { snapshot ->
                    SwitchrAccessibilityService.mruRuntimeHub.publishSnapshot(snapshot)
                    if (snapshot.isHydrated) {
                        SwitchrAccessibilityService.runtimeHub.syncMruOwnedFields(
                            appExclusions = snapshot.edgeExclusions,
                            pinnedSetBinding = snapshot.pinnedSetBinding,
                        )
                    }
                },
                onErrorLogger = { message, error -> Log.e(TAG, message, error) },
            )
            sharedEngine = engine
            engine
        }
    }
}

internal class AndroidHomePackageResolver(
    private val appContext: Context,
    private val ownPackageName: String = runCatching { appContext.packageName }
        .getOrDefault(MruEngine.DEFAULT_OWN_PACKAGE_NAME),
) : HomePackageResolver {
    override fun queryHomePackages(): Set<String> {
        val pm = runCatching { appContext.packageManager }.getOrNull() ?: return emptySet()
        val homeIntent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
        val resolved = LinkedHashSet<String>()

        runCatching {
            val infos = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.queryIntentActivities(
                    homeIntent,
                    PackageManager.ResolveInfoFlags.of(PackageManager.MATCH_ALL.toLong()),
                )
            } else {
                @Suppress("DEPRECATION")
                pm.queryIntentActivities(homeIntent, PackageManager.MATCH_ALL)
            }
            for (info in infos) {
                val pkg = info.activityInfo?.packageName?.trim()
                if (!pkg.isNullOrEmpty() && pkg != ownPackageName) {
                    resolved.add(pkg)
                }
            }
        }

        runCatching {
            val defaultInfo = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.resolveActivity(
                    homeIntent,
                    PackageManager.ResolveInfoFlags.of(PackageManager.MATCH_DEFAULT_ONLY.toLong()),
                )
            } else {
                @Suppress("DEPRECATION")
                pm.resolveActivity(homeIntent, PackageManager.MATCH_DEFAULT_ONLY)
            }
            val pkg = defaultInfo?.activityInfo?.packageName?.trim()
            if (!pkg.isNullOrEmpty() && pkg != ownPackageName) {
                resolved.add(pkg)
            }
        }

        return java.util.Set.copyOf(resolved)
    }
}

object AndroidUserHandleBridge {
    private const val USER_TYPE_PROFILE_MANAGED = "android.os.usertype.profile.MANAGED"
    private const val PER_USER_RANGE = 100_000
    private val USER_HANDLE_STRING_REGEX = Regex("""UserHandle\{(\d+)\}""")

    fun myUserId(): Int = (Process.myUid() / PER_USER_RANGE).coerceAtLeast(AppProfileKey.PERSONAL_USER_ID)

    fun extractUserId(userHandle: UserHandle): Int {
        runCatching {
            val parcel = Parcel.obtain()
            try {
                userHandle.writeToParcel(parcel, 0)
                parcel.setDataPosition(0)
                val uid = parcel.readInt()
                if (uid >= 0) return uid
            } finally {
                parcel.recycle()
            }
        }
        USER_HANDLE_STRING_REGEX.find(userHandle.toString())
            ?.groupValues
            ?.getOrNull(1)
            ?.toIntOrNull()
            ?.takeIf { it >= 0 }
            ?.let { return it }
        return myUserId()
    }

    fun listAccessibleProfiles(context: Context): List<UserHandle> {
        val myUid = myUserId()
        val collected = ArrayList<UserHandle>()
        runCatching {
            context.getSystemService(LauncherApps::class.java)?.profiles?.let(collected::addAll)
        }
        if (collected.isEmpty()) {
            runCatching {
                context.getSystemService(UserManager::class.java)?.userProfiles?.let(collected::addAll)
            }
        }
        val myHandle = runCatching { Process.myUserHandle() }.getOrNull()
        val byUserId = LinkedHashMap<Int, UserHandle>()
        if (myHandle != null) {
            byUserId[myUid] = myHandle
        }
        for (handle in collected) {
            val uid = extractUserId(handle)
            if (uid !in byUserId) {
                byUserId[uid] = handle
            }
        }
        if (byUserId.isEmpty() && myHandle != null) {
            byUserId[myUid] = myHandle
        }
        return java.util.List.copyOf(byUserId.values)
    }

    fun findUserHandle(context: Context, targetUserId: Int): UserHandle? {
        if (targetUserId < 0) return null
        if (targetUserId == myUserId()) {
            return runCatching { Process.myUserHandle() }.getOrNull()
        }
        return listAccessibleProfiles(context).firstOrNull { extractUserId(it) == targetUserId }
    }

    fun isManagedWorkProfile(
        context: Context,
        userHandle: UserHandle,
        userId: Int = extractUserId(userHandle),
    ): Boolean {
        if (userId == myUserId()) return false
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.VANILLA_ICE_CREAM) {
            val launcherApps = runCatching {
                context.getSystemService(LauncherApps::class.java)
            }.getOrNull()
            val userInfo = runCatching {
                launcherApps?.getLauncherUserInfo(userHandle)
            }.getOrNull()
            if (userInfo != null) {
                return userInfo.userType == USER_TYPE_PROFILE_MANAGED
            }
        }
        val badgedCheck = runCatching {
            val pm = context.packageManager
            pm.getUserBadgedLabel("App", userHandle).toString() != "App"
        }.getOrNull()
        return badgedCheck ?: (userId != myUserId())
    }
}

internal class AndroidLaunchableAppCatalog(
    private val appContext: Context,
    private val homeResolver: HomePackageResolver = AndroidHomePackageResolver(appContext),
    private val ownPackageName: String = runCatching { appContext.packageName }
        .getOrDefault(MruEngine.DEFAULT_OWN_PACKAGE_NAME),
) : LaunchableAppCatalog {
    override fun queryLaunchableApps(): CatalogSnapshot = runCatching {
        val excludedHomePackages = runCatching { homeResolver.queryHomePackages() }.getOrDefault(emptySet())
        val appsByKey = LinkedHashMap<AppProfileKey, LaunchableAppInfo>()
        val launcherApps = runCatching {
            appContext.getSystemService(LauncherApps::class.java)
        }.getOrNull()

        var anyProfileQueried = false
        if (launcherApps != null) {
            val profiles = AndroidUserHandleBridge.listAccessibleProfiles(appContext)
            for (profile in profiles) {
                val profileApps = runCatching { launcherApps.getActivityList(null, profile) }.getOrNull()
                    ?: continue
                anyProfileQueried = true
                val uid = AndroidUserHandleBridge.extractUserId(profile)
                val isWork = AndroidUserHandleBridge.isManagedWorkProfile(appContext, profile, uid)
                for (info in profileApps) {
                    val component = info.componentName ?: continue
                    val pkg = component.packageName.trim().takeIf {
                        it.isNotEmpty() && !it.contains('@') && it.none(Char::isWhitespace)
                    } ?: continue
                    if (pkg == ownPackageName || pkg in excludedHomePackages) continue
                    val key = AppProfileKey(pkg, uid)
                    val act = component.className.trim().takeIf { it.isNotEmpty() }
                    val existing = appsByKey[key]
                    if (existing != null) {
                        val replaceWithPreferred =
                            !HostedAppIdentityResolver.isPreferredPrimaryLauncherActivity(pkg, existing.activityName) &&
                                HostedAppIdentityResolver.isPreferredPrimaryLauncherActivity(pkg, act)
                        if (!replaceWithPreferred) continue
                    }
                    val label = runCatching { info.label?.toString()?.trim() }
                        .getOrNull()
                        ?.takeIf { it.isNotEmpty() }
                        ?: pkg
                    appsByKey[key] = LaunchableAppInfo(
                        packageName = pkg,
                        activityName = act,
                        label = label,
                        userId = uid,
                        isWorkProfile = isWork,
                    )
                }
            }
        }

        if (!anyProfileQueried) {
            val pm = appContext.packageManager ?: return@runCatching CatalogSnapshot(isAuthoritative = false)
            val launcherIntent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
            val resolveInfos = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.queryIntentActivities(launcherIntent, PackageManager.ResolveInfoFlags.of(0L))
            } else {
                @Suppress("DEPRECATION")
                pm.queryIntentActivities(launcherIntent, 0)
            }
            if (resolveInfos.isEmpty()) {
                return@runCatching CatalogSnapshot(isAuthoritative = false)
            }
            val uid = AndroidUserHandleBridge.myUserId()
            for (info in resolveInfos) {
                val activityInfo = info.activityInfo ?: continue
                val pkg = activityInfo.packageName?.trim()?.takeIf {
                    it.isNotEmpty() && !it.contains('@') && it.none(Char::isWhitespace)
                } ?: continue
                if (pkg == ownPackageName || pkg in excludedHomePackages) continue
                val key = AppProfileKey(pkg, uid)
                val act = activityInfo.name?.trim()?.takeIf { it.isNotEmpty() }
                val existing = appsByKey[key]
                if (existing != null) {
                    val replaceWithPreferred =
                        !HostedAppIdentityResolver.isPreferredPrimaryLauncherActivity(pkg, existing.activityName) &&
                            HostedAppIdentityResolver.isPreferredPrimaryLauncherActivity(pkg, act)
                    if (!replaceWithPreferred) continue
                }
                val label = runCatching { info.loadLabel(pm)?.toString()?.trim() }
                    .getOrNull()
                    ?.takeIf { it.isNotEmpty() }
                    ?: pkg
                appsByKey[key] = LaunchableAppInfo(
                    packageName = pkg,
                    activityName = act,
                    label = label,
                    userId = uid,
                    isWorkProfile = false,
                )
            }
        }

        if (appsByKey.isEmpty()) {
            CatalogSnapshot(isAuthoritative = false)
        } else {
            CatalogSnapshot.fromKeyedApps(appsByKey = appsByKey, isAuthoritative = true)
        }
    }.getOrDefault(CatalogSnapshot(isAuthoritative = false))
}

internal class AndroidImePackageResolver(
    private val appContext: Context,
) : ImePackageResolver {
    override fun queryImePackages(): Set<String> {
        val resolved = LinkedHashSet<String>()
        val imm = runCatching {
            appContext.getSystemService(InputMethodManager::class.java)
        }.getOrNull()

        runCatching {
            imm?.enabledInputMethodList?.forEach { info ->
                info.packageName?.trim()?.takeIf { it.isNotEmpty() }?.let(resolved::add)
            }
        }
        runCatching {
            imm?.inputMethodList?.forEach { info ->
                info.packageName?.trim()?.takeIf { it.isNotEmpty() }?.let(resolved::add)
            }
        }
        runCatching {
            val flattened = Settings.Secure.getString(
                appContext.contentResolver,
                Settings.Secure.DEFAULT_INPUT_METHOD,
            )
            ImePackageExtractor.extractPackageFromComponent(flattened)?.let(resolved::add)
        }
        return java.util.Set.copyOf(resolved)
    }
}

internal class AndroidUsageStatsGateway(
    private val appContext: Context,
) : UsageStatsGateway {
    override fun checkPermission(): UsageStatsPermissionState = runCatching {
        val appOps = appContext.getSystemService(AppOpsManager::class.java)
            ?: return@runCatching UsageStatsPermissionState.UNAVAILABLE
        val mode = appOps.unsafeCheckOpNoThrow(
            AppOpsManager.OPSTR_GET_USAGE_STATS,
            Process.myUid(),
            appContext.packageName,
        )
        when (mode) {
            AppOpsManager.MODE_ALLOWED -> UsageStatsPermissionState.GRANTED
            AppOpsManager.MODE_DEFAULT -> {
                val granted = appContext.checkCallingOrSelfPermission(
                    android.Manifest.permission.PACKAGE_USAGE_STATS,
                ) == PackageManager.PERMISSION_GRANTED
                if (granted) UsageStatsPermissionState.GRANTED else UsageStatsPermissionState.DENIED
            }
            else -> UsageStatsPermissionState.DENIED
        }
    }.getOrDefault(UsageStatsPermissionState.UNAVAILABLE)

    override fun queryResumeEvents(beginEpochMs: Long, endEpochMs: Long): List<UsageResumeEvent> {
        if (checkPermission() != UsageStatsPermissionState.GRANTED) return emptyList()
        if (endEpochMs < beginEpochMs) return emptyList()

        return runCatching {
            val usm = appContext.getSystemService(UsageStatsManager::class.java)
                ?: return@runCatching emptyList()
            val usageEvents = usm.queryEvents(beginEpochMs, endEpochMs)
                ?: return@runCatching emptyList()
            val event = UsageEvents.Event()
            val collected = ArrayList<UsageResumeEvent>()
            while (usageEvents.hasNextEvent()) {
                if (!usageEvents.getNextEvent(event)) break
                if (event.eventType == UsageEvents.Event.ACTIVITY_RESUMED) {
                    val pkg = event.packageName?.trim().orEmpty()
                    if (pkg.isNotEmpty()) {
                        val act = event.className?.trim()?.takeIf { it.isNotEmpty() }
                        collected += UsageResumeEvent(
                            packageName = pkg,
                            activityName = act,
                            timestampEpochMs = event.timeStamp,
                        )
                    }
                }
            }
            java.util.List.copyOf(collected)
        }.getOrDefault(emptyList())
    }

    override fun queryLifecycleEvents(beginEpochMs: Long, endEpochMs: Long): List<UsageLifecycleEvent> {
        if (checkPermission() != UsageStatsPermissionState.GRANTED) return emptyList()
        if (endEpochMs < beginEpochMs) return emptyList()

        return runCatching {
            val usm = appContext.getSystemService(UsageStatsManager::class.java)
                ?: return@runCatching emptyList()
            val usageEvents = usm.queryEvents(beginEpochMs, endEpochMs)
                ?: return@runCatching emptyList()
            val event = UsageEvents.Event()
            val collected = ArrayList<UsageLifecycleEvent>()
            while (usageEvents.hasNextEvent()) {
                if (!usageEvents.getNextEvent(event)) break
                val kind = when (event.eventType) {
                    UsageEvents.Event.ACTIVITY_RESUMED -> UsageLifecycleEventKind.ACTIVITY_RESUMED
                    UsageEvents.Event.ACTIVITY_PAUSED -> UsageLifecycleEventKind.ACTIVITY_PAUSED
                    UsageEvents.Event.ACTIVITY_STOPPED -> UsageLifecycleEventKind.ACTIVITY_STOPPED
                    else -> null
                } ?: continue
                val pkg = event.packageName?.trim().orEmpty()
                if (pkg.isNotEmpty()) {
                    val act = event.className?.trim()?.takeIf { it.isNotEmpty() }
                    collected += UsageLifecycleEvent(
                        packageName = pkg,
                        activityName = act,
                        kind = kind,
                        timestampEpochMs = event.timeStamp,
                    )
                }
            }
            java.util.List.copyOf(collected)
        }.getOrDefault(emptyList())
    }
}

internal class AndroidGlobalActionPerformer(
    private val service: AccessibilityService,
) : GlobalActionPerformer {
    override fun perform(action: SystemGlobalAction): Boolean = when (action) {
        SystemGlobalAction.HOME -> service.performGlobalAction(AccessibilityService.GLOBAL_ACTION_HOME)
        SystemGlobalAction.BACK -> service.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK)
        SystemGlobalAction.RECENTS -> service.performGlobalAction(AccessibilityService.GLOBAL_ACTION_RECENTS)
        SystemGlobalAction.LOCK_SCREEN -> service.performGlobalAction(AccessibilityService.GLOBAL_ACTION_LOCK_SCREEN)
        SystemGlobalAction.TOGGLE_SPLIT_SCREEN -> {
            @Suppress("DEPRECATION")
            service.performGlobalAction(AccessibilityService.GLOBAL_ACTION_TOGGLE_SPLIT_SCREEN)
        }
    }
}
