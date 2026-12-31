package com.switchr.app.ui

import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.AssistChip
import androidx.compose.material3.AssistChipDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.pm.PackageInfoCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import com.switchr.app.R
import com.switchr.app.iconpack.AppIconOverride
import com.switchr.app.iconpack.IconPackRepository
import com.switchr.app.iconpack.IconPackRuntimeSnapshot
import com.switchr.app.iconpack.IconShapeSpec
import com.switchr.app.iconpack.LegacyIconReshapeMode
import com.switchr.app.iconpack.SwitchrIconPackStoreProvider
import com.switchr.app.mru.MruEngine
import com.switchr.app.mru.MruMutationResult
import com.switchr.app.mru.MruRuntimeCommand
import com.switchr.app.mru.SwitchrMruStoreProvider
import com.switchr.app.privileged.PrivilegedConfigMutationResult
import com.switchr.app.privileged.PrivilegedConfigRepository
import com.switchr.app.privileged.ShizukuController
import com.switchr.app.privileged.StandardController
import com.switchr.app.privileged.SwitchrPrivilegedStoreProvider
import com.switchr.app.privileged.SystemBackMutationResult
import com.switchr.app.privileged.SystemBackSuppressionTarget
import com.switchr.app.render.SwitcherConfigMutationResult
import com.switchr.app.render.SwitcherConfigRepository
import com.switchr.app.render.SwitchrSwitcherConfigStoreProvider
import com.switchr.app.service.SwitchrAccessibilityService
import com.switchr.app.service.SwitchrNotificationListenerService
import com.switchr.app.trigger.BackCoexistenceMode
import com.switchr.app.trigger.EdgeTriggerConfigRepository
import com.switchr.app.trigger.EdgeTriggerMutationResult
import com.switchr.app.trigger.EdgeTriggerPersistedState
import com.switchr.app.trigger.SwitchrEdgeTriggerStoreProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MainActivity : ComponentActivity() {
    private val edgeTriggerConfigRepository: EdgeTriggerConfigRepository by lazy {
        SwitchrEdgeTriggerStoreProvider.getOrCreateRepository(applicationContext)
    }
    private val mruEngine: MruEngine by lazy {
        SwitchrMruStoreProvider.getOrCreateEngine(applicationContext)
    }
    private val iconPackRepository: IconPackRepository<Bitmap> by lazy {
        SwitchrIconPackStoreProvider.getOrCreateRepository(applicationContext)
    }
    private val switcherConfigRepository: SwitcherConfigRepository by lazy {
        SwitchrSwitcherConfigStoreProvider.getOrCreateRepository(applicationContext)
    }
    private val privilegedConfigRepository: PrivilegedConfigRepository by lazy {
        SwitchrPrivilegedStoreProvider.getOrCreateRepository(applicationContext)
    }
    private val shizukuController: ShizukuController by lazy {
        SwitchrPrivilegedStoreProvider.getOrCreateController(applicationContext)
    }
    private val fallbackController: StandardController by lazy {
        StandardController(applicationContext)
    }
    private val notificationListenerGrantedFlow = MutableStateFlow(false)
    private val installedAppVersion: AppVersionDisplay by lazy(LazyThreadSafetyMode.NONE) {
        resolveInstalledAppVersion()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        refreshNotificationListenerPermissionState()
        hydrateSubsystems()

        setContent {
            SwitchrTheme {
                val connectionState by SwitchrAccessibilityService.connectionState.collectAsStateWithLifecycle()
                val runtimeTriggerConfig by SwitchrAccessibilityService.triggerConfig.collectAsStateWithLifecycle()
                val persistedTriggerState by edgeTriggerConfigRepository.state.collectAsStateWithLifecycle()
                val authoritativeTriggerConfig = remember(persistedTriggerState, runtimeTriggerConfig) {
                    persistedTriggerState.applyToConfig(runtimeTriggerConfig)
                }
                val triggerPersistence by SwitchrAccessibilityService.triggerPersistenceState.collectAsStateWithLifecycle()
                val triggerDiagnostics by SwitchrAccessibilityService.triggerDiagnostics.collectAsStateWithLifecycle()
                val mruState by SwitchrAccessibilityService.mruState.collectAsStateWithLifecycle()
                val iconPackState by SwitchrAccessibilityService.iconPackState.collectAsStateWithLifecycle()
                val persistedSwitcherConfig by switcherConfigRepository.state.collectAsStateWithLifecycle()
                val switcherTelemetry by SwitchrAccessibilityService.switcherTelemetry.collectAsStateWithLifecycle()
                val privilegedCapability by SwitchrAccessibilityService.privilegedCapabilityState.collectAsStateWithLifecycle()
                val shizukuDiagnostics by SwitchrAccessibilityService.shizukuDiagnosticsState.collectAsStateWithLifecycle()
                val debugTraceSnapshot by SwitchrAccessibilityService.debugTraceState.collectAsStateWithLifecycle()
                val notificationListenerGranted by notificationListenerGrantedFlow.collectAsStateWithLifecycle()

                LaunchedEffect(
                    iconPackState.isHydrated,
                    iconPackState.resolvedAccentsByApp,
                    connectionState.isConnected,
                ) {
                    if (!connectionState.isConnected && iconPackState.isHydrated) {
                        mruEngine.updateAccentColorsByApp(iconPackState.resolvedAccentsByApp)
                    }
                }

                var selectedTab by rememberSaveable { mutableStateOf(SettingsTab.TRIGGERS) }
                var onboardingDismissedForSession by rememberSaveable { mutableStateOf(false) }
                var manualOnboardingRequested by rememberSaveable { mutableStateOf(false) }

                val showOnboarding = OnboardingUiStateResolver.shouldShowOnboarding(
                    persistence = triggerPersistence,
                    dismissedInMemory = onboardingDismissedForSession,
                    manualOpenRequested = manualOnboardingRequested,
                )

                val degradedDomains = buildList {
                    if (triggerPersistence.isPersistenceDegraded) add("Triggers")
                    if (mruState.isPersistenceDegraded) add("MRU")
                    if (iconPackState.isPersistenceDegraded) add("IconPacks")
                    if (switcherTelemetry.isPersistenceDegraded) add("Switcher")
                    if (shizukuDiagnostics.isPersistenceDegraded) add("Shizuku")
                }

                SwitchrMainShell(
                    selectedTab = selectedTab,
                    onSelectTab = { selectedTab = it },
                    isServiceConnected = connectionState.isConnected,
                    degradedDomainsSummary = degradedDomains.takeIf { it.isNotEmpty() }?.joinToString(", "),
                    onOpenOnboarding = { manualOnboardingRequested = true },
                    onOpenAccessibilitySettings = ::openAccessibilitySettings,
                    onOpenAppDetailsSettings = ::openAppDetailsSettings,
                ) { contentModifier ->
                    when (selectedTab) {
                        SettingsTab.TRIGGERS -> TriggerEditorScreen(
                            triggerConfig = authoritativeTriggerConfig,
                            pinnedSetBinding = mruState.pinnedSetBinding,
                            onApplyLivePreviewConfig = { previewConfig ->
                                SwitchrAccessibilityService.runtimeHub.applyTriggerSettings(
                                    EdgeTriggerPersistedState.fromConfig(
                                        config = previewConfig,
                                        onboardingCompleted = persistedTriggerState.onboardingCompleted,
                                    ),
                                )
                            },
                            onCommitTriggerConfig = { transform ->
                                val wasExtended = edgeTriggerConfigRepository.state.value.coexistenceMode ==
                                    BackCoexistenceMode.EXTENDED_ABOVE_200DP
                                var committedOk = false
                                try {
                                    committedOk = edgeTriggerConfigRepository.updateFromConfig(transform) is EdgeTriggerMutationResult.Committed
                                    if (committedOk &&
                                        edgeTriggerConfigRepository.state.value.coexistenceMode == BackCoexistenceMode.STANDARD_200DP_CAP &&
                                        shizukuController.isSystemBackControlAvailable &&
                                        (shizukuController.shouldAutoRestoreSystemBack() ||
                                            (wasExtended && !shizukuController.diagnosticsSnapshot.systemBackState.isKnown))
                                    ) {
                                        lifecycleScope.launch(Dispatchers.IO) {
                                            runCatching { shizukuController.restoreSystemBackGesture() }
                                        }
                                    }
                                    committedOk
                                } finally {
                                    if (!committedOk) {
                                        SwitchrAccessibilityService.runtimeHub.applyTriggerSettings(
                                            edgeTriggerConfigRepository.state.value,
                                        )
                                    }
                                }
                            },
                            onSetPinnedSetBinding = { binding ->
                                lifecycleScope.launch {
                                    mruEngine.setPinnedSetBinding(binding)
                                }
                            },
                            onResetTriggers = {
                                lifecycleScope.launch {
                                    val wasExtended = edgeTriggerConfigRepository.state.value.coexistenceMode ==
                                        BackCoexistenceMode.EXTENDED_ABOVE_200DP
                                    val resetOk = edgeTriggerConfigRepository.resetTriggerSettings() is EdgeTriggerMutationResult.Committed
                                    if (resetOk &&
                                        edgeTriggerConfigRepository.state.value.coexistenceMode == BackCoexistenceMode.STANDARD_200DP_CAP &&
                                        shizukuController.isSystemBackControlAvailable &&
                                        (shizukuController.shouldAutoRestoreSystemBack() ||
                                            (wasExtended && !shizukuController.diagnosticsSnapshot.systemBackState.isKnown))
                                    ) {
                                        lifecycleScope.launch(Dispatchers.IO) {
                                            runCatching { shizukuController.restoreSystemBackGesture() }
                                        }
                                    }
                                }
                            },
                            modifier = contentModifier,
                            isServiceConnected = connectionState.isConnected,
                            shizukuDiagnostics = shizukuDiagnostics,
                            onRefreshSystemBackState = {
                                withContext(Dispatchers.IO) {
                                    shizukuController.refreshStatus()
                                    if (shizukuController.isSystemBackControlAvailable) {
                                        runCatching { shizukuController.querySystemBackGestureState() }
                                    }
                                    Unit
                                }
                            },
                            onSetSystemBackSuppression = { target ->
                                if (target != SystemBackSuppressionTarget.NONE &&
                                    !SwitchrAccessibilityService.connectionState.value.isConnected
                                ) {
                                    SystemBackMutationResult.FailedSafe(
                                        reason = "accessibility_service_disconnected",
                                        state = shizukuController.diagnosticsSnapshot.systemBackState,
                                    )
                                } else {
                                    withContext(Dispatchers.IO) {
                                        shizukuController.setSystemBackSuppression(target)
                                    }
                                }
                            },
                            onGrantWriteSecureSettings = {
                                withContext(Dispatchers.IO) {
                                    shizukuController.grantWriteSecureSettingsViaShizuku()
                                }
                            },
                            onCopyWriteSecureSettingsAdbCommand = ::copyWriteSecureSettingsAdbCommand,
                        )

                        SettingsTab.SLIDE_AND_BAR -> SwitcherSettingsScreen(
                            switcherConfig = persistedSwitcherConfig,
                            privilegedCapability = privilegedCapability,
                            mruSnapshot = mruState,
                            onApplyLivePreviewConfig = { previewConfig ->
                                SwitchrAccessibilityService.switcherRuntimeHub.publishConfig(previewConfig)
                            },
                            onCommitSwitcherConfig = { transform ->
                                var committedOk = false
                                try {
                                    committedOk = switcherConfigRepository.updateConfig(transform) is SwitcherConfigMutationResult.Committed
                                    committedOk
                                } finally {
                                    if (!committedOk) {
                                        SwitchrAccessibilityService.switcherRuntimeHub.publishConfig(
                                            switcherConfigRepository.state.value,
                                        )
                                    }
                                }
                            },
                            onResetSwitcher = {
                                lifecycleScope.launch {
                                    switcherConfigRepository.resetConfig()
                                }
                            },
                            notificationListenerGranted = notificationListenerGranted,
                            onOpenNotificationListenerSettings = ::openNotificationListenerSettings,
                            modifier = contentModifier,
                        )

                        SettingsTab.APPS -> AppsManagementScreen(
                            mruSnapshot = mruState,
                            iconPackRepository = iconPackRepository,
                            iconPackGeneration = iconPackState.generation,
                            onPinApp = { slot, pkg, act, uid ->
                                lifecycleScope.launch {
                                    mruEngine.pinApp(
                                        slot = slot,
                                        packageName = pkg,
                                        activityName = act,
                                        userId = uid,
                                    )
                                }
                            },
                            onUnpinApp = { slot, spec ->
                                lifecycleScope.launch {
                                    mruEngine.unpinApp(
                                        slot = slot,
                                        packageName = spec.packageName,
                                        secondaryPackageName = spec.secondaryPackageName,
                                        userId = spec.userId,
                                        secondaryUserId = spec.secondaryUserId,
                                    )
                                }
                            },
                            onReorderPinnedSlot = { slot, fromIdx, toIdx ->
                                lifecycleScope.launch {
                                    mruEngine.reorderPinnedSlot(slot, fromIdx, toIdx)
                                }
                            },
                            onReplacePinnedSlot = { slot, ordered ->
                                mruEngine.replacePinnedSlot(slot, ordered) is MruMutationResult.Committed
                            },
                            onSetPinnedSetBinding = { binding ->
                                lifecycleScope.launch {
                                    mruEngine.setPinnedSetBinding(binding)
                                }
                            },
                            onSetBlacklisted = { pkg, uid, blocked ->
                                lifecycleScope.launch {
                                    mruEngine.setPackageBlacklisted(pkg, blocked, uid)
                                }
                            },
                            onSetEdgeExclusion = { pkg, uid, mode ->
                                lifecycleScope.launch {
                                    mruEngine.setEdgeExclusion(pkg, mode, uid)
                                }
                            },
                            onCreateAppPair = { slot, primary, secondary ->
                                lifecycleScope.launch {
                                    mruEngine.pinAppPair(
                                        slot = slot,
                                        primary = primary.profileKey,
                                        secondary = secondary.profileKey,
                                        activityName = primary.activityName,
                                    )
                                }
                            },
                            modifier = contentModifier,
                        )

                        SettingsTab.ICONS_AND_DIAG -> IconPacksAndDiagnosticsScreen(
                            iconPackState = iconPackState,
                            iconPackRepository = iconPackRepository,
                            mruSnapshot = mruState,
                            triggerConfig = authoritativeTriggerConfig,
                            triggerDiagnostics = triggerDiagnostics,
                            switcherTelemetry = switcherTelemetry,
                            serviceConnected = connectionState.isConnected,
                            shizukuDiagnostics = shizukuDiagnostics,
                            onSetShizukuEnabled = { enabled ->
                                lifecycleScope.launch(Dispatchers.IO) {
                                    val res = privilegedConfigRepository.setShizukuEnabled(enabled)
                                    if (res is PrivilegedConfigMutationResult.Committed &&
                                        shizukuController.isSystemBackControlAvailable
                                    ) {
                                        runCatching { shizukuController.querySystemBackGestureState() }
                                    }
                                }
                            },
                            onRequestShizukuPermission = {
                                lifecycleScope.launch(Dispatchers.IO) {
                                    shizukuController.requestShizukuPermission()
                                }
                            },
                            onResetShizukuCircuitBreaker = {
                                lifecycleScope.launch(Dispatchers.IO) {
                                    shizukuController.resetCircuitBreakerAndProbe()
                                    if (shizukuController.isSystemBackControlAvailable) {
                                        runCatching { shizukuController.querySystemBackGestureState() }
                                    }
                                }
                            },
                            onRefreshShizukuDiagnostics = {
                                lifecycleScope.launch(Dispatchers.IO) {
                                    shizukuController.refreshStatus()
                                    if (shizukuController.isSystemBackControlAvailable) {
                                        runCatching { shizukuController.querySystemBackGestureState() }
                                    }
                                }
                            },
                            onSelectIconPack = { packPkg ->
                                lifecycleScope.launch {
                                    iconPackRepository.setActiveIconPack(packPkg)
                                }
                            },
                            onRescanPacks = {
                                lifecycleScope.launch {
                                    val snap = iconPackRepository.refreshInstalledPacks()
                                    syncAccentsIfServiceDisconnected(snap)
                                }
                            },
                            onSetMonochromeFallback = { enabled ->
                                lifecycleScope.launch {
                                    iconPackRepository.setThemedMonochromeFallback(enabled)
                                }
                            },
                            onSetIconShape = { shapeSpec: IconShapeSpec ->
                                lifecycleScope.launch {
                                    iconPackRepository.setIconShape(shapeSpec)
                                }
                            },
                            onSetLegacyReshapeMode = { reshapeMode: LegacyIconReshapeMode ->
                                lifecycleScope.launch {
                                    iconPackRepository.setLegacyReshapeMode(reshapeMode)
                                }
                            },
                            onSetCustomOverride = { component, packPkg, drawableName ->
                                lifecycleScope.launch {
                                    iconPackRepository.setAppOverride(
                                        component = component,
                                        override = AppIconOverride.CustomPackDrawable(
                                            packPackageName = packPkg,
                                            drawableName = drawableName,
                                        ),
                                    )
                                }
                            },
                            onForceSystemOverride = { component ->
                                lifecycleScope.launch {
                                    iconPackRepository.setAppOverride(
                                        component = component,
                                        override = AppIconOverride.ForceSystemDefault,
                                    )
                                }
                            },
                            onClearOverride = { component ->
                                lifecycleScope.launch {
                                    iconPackRepository.clearAppOverride(component)
                                }
                            },
                            onClearAllOverrides = {
                                lifecycleScope.launch {
                                    iconPackRepository.clearAllOverrides()
                                }
                            },
                            onEvictRamCache = {
                                lifecycleScope.launch {
                                    iconPackRepository.evictMemoryCacheOnly()
                                }
                            },
                            onClearAllCaches = {
                                lifecycleScope.launch {
                                    iconPackRepository.clearCaches()
                                }
                            },
                            onToggleDiagnosticOverlay = { visible ->
                                lifecycleScope.launch {
                                    edgeTriggerConfigRepository.updateTriggerSettings {
                                        it.copy(diagnosticOverlayVisible = visible)
                                    }
                                }
                            },
                            onResetSwipeTelemetry = {
                                SwitchrAccessibilityService.resetSwipeTelemetry()
                            },
                            onResetSwitcherTelemetry = {
                                SwitchrAccessibilityService.resetSwitcherTelemetry()
                            },
                            onRerunBootstrap = {
                                lifecycleScope.launch {
                                    mruEngine.refreshBootstrap()
                                }
                            },
                            onQuickSwitch = {
                                if (connectionState.isConnected) {
                                    SwitchrAccessibilityService.dispatchMruCommand(
                                        MruRuntimeCommand.QuickSwitchPrevious,
                                    )
                                } else {
                                    mruState.quickSwitchTarget?.let { target ->
                                        fallbackController.launchApp(
                                            target.packageName,
                                            persistedSwitcherConfig.appLaunchTransitionMode,
                                        )
                                    }
                                }
                            },
                            onDispatchGlobalAction = { action ->
                                SwitchrAccessibilityService.dispatchMruCommand(
                                    MruRuntimeCommand.PerformGlobalAction(action),
                                )
                            },
                            debugTracingEnabled = persistedSwitcherConfig.debugTracingEnabled,
                            debugTraceSnapshot = debugTraceSnapshot,
                            onSetDebugTracingEnabled = { enabled ->
                                lifecycleScope.launch {
                                    val result = switcherConfigRepository.updateConfig {
                                        it.copy(debugTracingEnabled = enabled)
                                    }
                                    if (result !is SwitcherConfigMutationResult.Committed) {
                                        SwitchrAccessibilityService.switcherRuntimeHub.publishConfig(
                                            switcherConfigRepository.state.value,
                                        )
                                    }
                                }
                            },
                            onClearDebugTrace = {
                                SwitchrAccessibilityService.clearDebugTrace()
                            },
                            appVersion = installedAppVersion,
                            onOpenGitHubReleases = ::openGitHubReleasesLatest,
                            onCopyObtainiumUrl = ::copyObtainiumRepoUrl,
                            onGrantWriteSecureSettings = {
                                withContext(Dispatchers.IO) {
                                    shizukuController.grantWriteSecureSettingsViaShizuku()
                                }
                            },
                            onCopyWriteSecureSettingsAdbCommand = ::copyWriteSecureSettingsAdbCommand,
                            modifier = contentModifier,
                        )
                    }
                }

                if (showOnboarding) {
                    OnboardingSheet(
                        connectionState = connectionState,
                        usageStatsPermission = mruState.usageStatsPermission,
                        privilegedCapability = privilegedCapability,
                        shizukuDiagnostics = shizukuDiagnostics,
                        onSetShizukuEnabled = { enabled ->
                            lifecycleScope.launch(Dispatchers.IO) {
                                val res = privilegedConfigRepository.setShizukuEnabled(enabled)
                                if (res is PrivilegedConfigMutationResult.Committed &&
                                    shizukuController.isSystemBackControlAvailable
                                ) {
                                    runCatching { shizukuController.querySystemBackGestureState() }
                                }
                            }
                        },
                        onRequestShizukuPermission = {
                            lifecycleScope.launch(Dispatchers.IO) {
                                shizukuController.requestShizukuPermission()
                            }
                        },
                        onResetShizukuCircuitBreaker = {
                            lifecycleScope.launch(Dispatchers.IO) {
                                shizukuController.resetCircuitBreakerAndProbe()
                                if (shizukuController.isSystemBackControlAvailable) {
                                    runCatching { shizukuController.querySystemBackGestureState() }
                                }
                            }
                        },
                        onOpenAppDetailsSettings = ::openAppDetailsSettings,
                        onOpenAccessibilitySettings = ::openAccessibilitySettings,
                        onOpenUsageAccessSettings = ::openUsageAccessSettings,
                        onRefreshBootstrap = {
                            lifecycleScope.launch {
                                mruEngine.refreshBootstrap()
                            }
                        },
                        onSkip = {
                            onboardingDismissedForSession = true
                            manualOnboardingRequested = false
                            lifecycleScope.launch {
                                edgeTriggerConfigRepository.setOnboardingCompleted(true)
                            }
                        },
                        onFinish = {
                            onboardingDismissedForSession = true
                            manualOnboardingRequested = false
                            lifecycleScope.launch {
                                edgeTriggerConfigRepository.setOnboardingCompleted(true)
                            }
                        },
                        onDismissForSession = {
                            onboardingDismissedForSession = true
                            manualOnboardingRequested = false
                        },
                    )
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        refreshNotificationListenerPermissionState()
        lifecycleScope.launch {
            mruEngine.refreshBootstrap()
        }
        lifecycleScope.launch {
            val iconSnap = iconPackRepository.refreshInstalledPacks()
            syncAccentsIfServiceDisconnected(iconSnap)
        }
        lifecycleScope.launch {
            edgeTriggerConfigRepository.hydrate()
        }
        lifecycleScope.launch {
            switcherConfigRepository.hydrate()
        }
        lifecycleScope.launch(Dispatchers.IO) {
            SwitchrPrivilegedStoreProvider.hydrateAndRefresh(applicationContext)
        }
    }

    private fun hydrateSubsystems() {
        lifecycleScope.launch {
            edgeTriggerConfigRepository.hydrate()
        }
        lifecycleScope.launch {
            mruEngine.hydrate()
        }
        lifecycleScope.launch {
            val iconSnap = iconPackRepository.refreshInstalledPacks()
            syncAccentsIfServiceDisconnected(iconSnap)
        }
        lifecycleScope.launch {
            switcherConfigRepository.hydrate()
        }
        lifecycleScope.launch(Dispatchers.IO) {
            SwitchrPrivilegedStoreProvider.hydrateAndRefresh(applicationContext)
        }
    }

    private suspend fun syncAccentsIfServiceDisconnected(snapshot: IconPackRuntimeSnapshot) {
        if (!snapshot.isHydrated) return
        if (SwitchrAccessibilityService.connectionState.value.isConnected) return
        mruEngine.updateAccentColorsByApp(snapshot.resolvedAccentsByApp)
    }

    private fun openAppDetailsSettings() {
        val launched = runCatching {
            val intent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                data = Uri.fromParts("package", packageName, null)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            startActivity(intent)
        }.isSuccess
        if (!launched) {
            runCatching {
                startActivity(
                    Intent(Settings.ACTION_SETTINGS).apply {
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    },
                )
            }
        }
    }

    private fun openAccessibilitySettings() {
        runCatching {
            startActivity(
                Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                },
            )
        }
    }

    private fun refreshNotificationListenerPermissionState() {
        val enabledFlat = runCatching {
            Settings.Secure.getString(contentResolver, "enabled_notification_listeners")
        }.getOrNull()
        notificationListenerGrantedFlow.value = NotificationListenerPermissionChecker.isServiceEnabled(
            enabledListenersFlat = enabledFlat,
            ownPackageName = packageName,
            serviceClassName = SwitchrNotificationListenerService::class.java.name,
        )
    }

    private fun openNotificationListenerSettings() {
        val launched = runCatching {
            startActivity(
                Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            )
        }.isSuccess
        if (!launched) {
            openAppDetailsSettings()
        }
    }

    private fun openUsageAccessSettings() {
        val launched = runCatching {
            startActivity(
                Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                },
            )
        }.isSuccess
        if (!launched) {
            openAppDetailsSettings()
        }
    }

    private fun resolveInstalledAppVersion(): AppVersionDisplay {
        val info = try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                packageManager.getPackageInfo(
                    packageName,
                    PackageManager.PackageInfoFlags.of(0L),
                )
            } else {
                @Suppress("DEPRECATION")
                packageManager.getPackageInfo(packageName, 0)
            }
        } catch (_: PackageManager.NameNotFoundException) {
            null
        } catch (_: RuntimeException) {
            null
        }
        val rawCode = info?.let {
            runCatching { PackageInfoCompat.getLongVersionCode(it) }.getOrNull()
        }
        return AppVersionDisplay.resolveSafe(
            rawVersionName = info?.versionName,
            rawVersionCode = rawCode,
        )
    }

    private fun openGitHubReleasesLatest(): Boolean = try {
        val intent = Intent(
            Intent.ACTION_VIEW,
            Uri.parse(AppUpdateLinks.GITHUB_RELEASES_LATEST_URL),
        ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        startActivity(intent)
        true
    } catch (_: ActivityNotFoundException) {
        false
    } catch (_: SecurityException) {
        false
    } catch (_: RuntimeException) {
        false
    }

    private fun copyObtainiumRepoUrl(): Boolean = try {
        val clipboard = getSystemService(ClipboardManager::class.java) ?: return false
        clipboard.setPrimaryClip(
            ClipData.newPlainText(
                getString(R.string.updates_obtainium_clip_label),
                AppUpdateLinks.GITHUB_REPO_URL,
            ),
        )
        true
    } catch (_: SecurityException) {
        false
    } catch (_: RuntimeException) {
        false
    }

    private fun copyWriteSecureSettingsAdbCommand(): Boolean = try {
        val command = ShizukuController.buildAdbGrantWriteSecureSettingsCommand(packageName)
        val clipboard = getSystemService(ClipboardManager::class.java) ?: return false
        clipboard.setPrimaryClip(
            ClipData.newPlainText(
                getString(R.string.wss_adb_clip_label),
                command,
            ),
        )
        true
    } catch (_: IllegalArgumentException) {
        false
    } catch (_: SecurityException) {
        false
    } catch (_: RuntimeException) {
        false
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun SwitchrMainShell(
    selectedTab: SettingsTab,
    onSelectTab: (SettingsTab) -> Unit,
    isServiceConnected: Boolean,
    degradedDomainsSummary: String?,
    onOpenOnboarding: () -> Unit,
    onOpenAccessibilitySettings: () -> Unit,
    onOpenAppDetailsSettings: () -> Unit,
    content: @Composable (Modifier) -> Unit,
) {
    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Column {
                        Text(
                            text = stringResource(R.string.app_name),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Text(
                            text = stringResource(R.string.main_privacy_badge),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                        )
                    }
                },
                actions = {
                    AssistChip(
                        onClick = if (isServiceConnected) onOpenOnboarding else onOpenAccessibilitySettings,
                        colors = AssistChipDefaults.assistChipColors(
                            containerColor = if (isServiceConnected) {
                                MaterialTheme.colorScheme.primaryContainer
                            } else {
                                MaterialTheme.colorScheme.errorContainer
                            },
                            labelColor = if (isServiceConnected) {
                                MaterialTheme.colorScheme.onPrimaryContainer
                            } else {
                                MaterialTheme.colorScheme.onErrorContainer
                            },
                            leadingIconContentColor = if (isServiceConnected) {
                                MaterialTheme.colorScheme.onPrimaryContainer
                            } else {
                                MaterialTheme.colorScheme.onErrorContainer
                            },
                        ),
                        leadingIcon = {
                            Icon(
                                imageVector = if (isServiceConnected) {
                                    SwitchrIcons.CheckCircle
                                } else {
                                    SwitchrIcons.Warning
                                },
                                contentDescription = null,
                                modifier = Modifier.size(16.dp),
                            )
                        },
                        label = {
                            Text(
                                text = stringResource(
                                    if (isServiceConnected) {
                                        R.string.main_service_chip_connected
                                    } else {
                                        R.string.main_service_chip_disconnected
                                    },
                                ),
                                style = MaterialTheme.typography.labelSmall,
                            )
                        },
                    )
                    IconButton(onClick = onOpenOnboarding) {
                        Icon(
                            imageVector = SwitchrIcons.Help,
                            contentDescription = stringResource(R.string.main_open_onboarding_cd),
                        )
                    }
                },
            )
        },
        bottomBar = {
            NavigationBar {
                val tabs = listOf(
                    Triple(
                        SettingsTab.TRIGGERS,
                        SwitchrIcons.Triggers,
                        stringResource(R.string.nav_tab_triggers),
                    ),
                    Triple(
                        SettingsTab.SLIDE_AND_BAR,
                        SwitchrIcons.SlideAndBar,
                        stringResource(R.string.nav_tab_slide_bar),
                    ),
                    Triple(
                        SettingsTab.APPS,
                        SwitchrIcons.Apps,
                        stringResource(R.string.nav_tab_apps),
                    ),
                    Triple(
                        SettingsTab.ICONS_AND_DIAG,
                        SwitchrIcons.IconsAndDiag,
                        stringResource(R.string.nav_tab_icons),
                    ),
                )
                tabs.forEach { (tab, icon, label) ->
                    NavigationBarItem(
                        selected = selectedTab == tab,
                        onClick = { onSelectTab(tab) },
                        icon = { Icon(imageVector = icon, contentDescription = label) },
                        label = { Text(text = label, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                    )
                }
            }
        },
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding),
        ) {
            if (!isServiceConnected) {
                Card(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 8.dp),
                    colors = CardDefaults.cardColors(
                        containerColor = MaterialTheme.colorScheme.secondaryContainer,
                    ),
                ) {
                    Column(
                        modifier = Modifier.padding(12.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Text(
                            text = stringResource(R.string.main_banner_disconnected_title),
                            style = MaterialTheme.typography.titleSmall,
                        )
                        Text(
                            text = stringResource(R.string.main_banner_disconnected_body),
                            style = MaterialTheme.typography.bodySmall,
                        )
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            FilledTonalButton(
                                onClick = onOpenAccessibilitySettings,
                                modifier = Modifier.weight(1f),
                            ) {
                                Text(
                                    text = stringResource(R.string.main_banner_open_accessibility),
                                    style = MaterialTheme.typography.labelSmall,
                                )
                            }
                            OutlinedButton(
                                onClick = onOpenAppDetailsSettings,
                                modifier = Modifier.weight(0.9f),
                            ) {
                                Text(
                                    text = stringResource(R.string.main_banner_open_app_info),
                                    style = MaterialTheme.typography.labelSmall,
                                )
                            }
                        }
                    }
                }
            }

            if (degradedDomainsSummary != null) {
                Card(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 4.dp),
                    colors = CardDefaults.cardColors(
                        containerColor = MaterialTheme.colorScheme.errorContainer,
                    ),
                ) {
                    Text(
                        text = stringResource(R.string.main_banner_degraded_storage, degradedDomainsSummary),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onErrorContainer,
                        modifier = Modifier.padding(12.dp),
                    )
                }
            }

            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f),
            ) {
                content(Modifier.fillMaxSize())
            }
        }
    }
}

@Composable
private fun SwitchrTheme(content: @Composable () -> Unit) {
    val context = LocalContext.current
    val darkTheme = isSystemInDarkTheme()
    val colorScheme = if (darkTheme) {
        dynamicDarkColorScheme(context)
    } else {
        dynamicLightColorScheme(context)
    }
    MaterialTheme(
        colorScheme = colorScheme,
        content = content,
    )
}
