package com.switchr.app.ui

import android.content.Intent
import android.graphics.Bitmap
import android.os.Bundle
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import com.switchr.app.R
import com.switchr.app.iconpack.AppIconOverride
import com.switchr.app.iconpack.CachedAppIcon
import com.switchr.app.iconpack.IconPackRepository
import com.switchr.app.iconpack.IconPackRuntimeSnapshot
import com.switchr.app.iconpack.NormalizedComponent
import com.switchr.app.iconpack.SwitchrIconPackStoreProvider
import com.switchr.app.model.EdgeSide
import com.switchr.app.mru.MruEngine
import com.switchr.app.mru.MruRuntimeCommand
import com.switchr.app.mru.MruRuntimeSnapshot
import com.switchr.app.mru.SwitchrMruStoreProvider
import com.switchr.app.mru.SystemGlobalAction
import com.switchr.app.privileged.LaunchAppResult
import com.switchr.app.privileged.StandardController
import com.switchr.app.render.SlideVerticalAction
import com.switchr.app.render.SlideVisualPreset
import com.switchr.app.render.SwitcherConfig
import com.switchr.app.render.SwitcherConfigRepository
import com.switchr.app.render.SwitcherTelemetryState
import com.switchr.app.render.SwitchrSwitcherConfigStoreProvider
import com.switchr.app.service.ServiceConnectionState
import com.switchr.app.service.SwitchrAccessibilityService
import com.switchr.app.trigger.BackCoexistenceMode
import com.switchr.app.trigger.EdgeBehaviorConfig
import com.switchr.app.trigger.EdgeExclusionMode
import com.switchr.app.trigger.EdgeRole
import com.switchr.app.trigger.EdgeStripRuntimeState
import com.switchr.app.trigger.EdgeTriggerConfig
import com.switchr.app.trigger.EdgeTriggerDiagnosticsState
import com.switchr.app.trigger.ExtendedBackDelegationMode
import com.switchr.app.trigger.ImeBehavior
import com.switchr.app.trigger.OrientationTriggerProfile
import com.switchr.app.trigger.PinnedSetBinding
import com.switchr.app.trigger.PinnedSetSlot
import com.switchr.app.trigger.ScreenOrientation
import java.util.Locale
import kotlin.math.roundToInt
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {
    private val mruEngine: MruEngine by lazy {
        SwitchrMruStoreProvider.getOrCreateEngine(applicationContext)
    }
    private val iconPackRepository: IconPackRepository<Bitmap> by lazy {
        SwitchrIconPackStoreProvider.getOrCreateRepository(applicationContext)
    }
    private val switcherConfigRepository: SwitcherConfigRepository by lazy {
        SwitchrSwitcherConfigStoreProvider.getOrCreateRepository(applicationContext)
    }
    private val fallbackController: StandardController by lazy {
        StandardController(applicationContext)
    }
    private val activityController: StandardController by lazy {
        StandardController.forActivity(this)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        lifecycleScope.launch {
            val hydrated = mruEngine.hydrate()
            seedTriggerHubIfDisconnected(hydrated)
        }
        lifecycleScope.launch {
            val iconSnap = iconPackRepository.refreshInstalledPacks()
            syncAccentsIfServiceDisconnected(iconSnap)
        }
        lifecycleScope.launch {
            switcherConfigRepository.hydrate()
        }
        setContent {
            SwitchrTheme {
                val connectionState by SwitchrAccessibilityService.connectionState.collectAsStateWithLifecycle()
                val triggerConfig by SwitchrAccessibilityService.triggerConfig.collectAsStateWithLifecycle()
                val triggerDiagnostics by SwitchrAccessibilityService.triggerDiagnostics.collectAsStateWithLifecycle()
                val mruState by SwitchrAccessibilityService.mruState.collectAsStateWithLifecycle()
                val iconPackState by SwitchrAccessibilityService.iconPackState.collectAsStateWithLifecycle()
                val switcherConfig by SwitchrAccessibilityService.switcherConfig.collectAsStateWithLifecycle()
                val switcherTelemetry by SwitchrAccessibilityService.switcherTelemetry.collectAsStateWithLifecycle()

                LaunchedEffect(
                    iconPackState.isHydrated,
                    iconPackState.resolvedAccentsByPackage,
                    connectionState.isConnected,
                ) {
                    if (!connectionState.isConnected && iconPackState.isHydrated) {
                        mruEngine.updateAccentColors(iconPackState.resolvedAccentsByPackage)
                    }
                }

                MainStatusScreen(
                    connectionState = connectionState,
                    triggerConfig = triggerConfig,
                    triggerDiagnostics = triggerDiagnostics,
                    mruState = mruState,
                    iconPackState = iconPackState,
                    iconPackRepository = iconPackRepository,
                    switcherConfig = switcherConfig,
                    switcherTelemetry = switcherTelemetry,
                    onUpdateSwitcherConfig = { transform ->
                        lifecycleScope.launch {
                            switcherConfigRepository.updateConfig(transform)
                        }
                    },
                    onResetSwitcherConfig = {
                        lifecycleScope.launch {
                            switcherConfigRepository.resetConfig()
                        }
                    },
                    onResetSwitcherTelemetry = {
                        SwitchrAccessibilityService.resetSwitcherTelemetry()
                    },
                    ownPackageName = packageName,
                    onOpenAccessibilitySettings = {
                        runCatching {
                            val intent = Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).apply {
                                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                            }
                            startActivity(intent)
                        }
                    },
                    onOpenUsageAccessSettings = {
                        runCatching {
                            val intent = Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS).apply {
                                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                            }
                            startActivity(intent)
                        }
                    },
                    onRefreshBootstrap = {
                        lifecycleScope.launch {
                            val refreshed = mruEngine.refreshBootstrap()
                            seedTriggerHubIfDisconnected(refreshed)
                        }
                    },
                    onPerformGlobalAction = { action ->
                        SwitchrAccessibilityService.dispatchMruCommand(
                            MruRuntimeCommand.PerformGlobalAction(action),
                        )
                    },
                    onQuickSwitch = {
                        if (connectionState.isConnected) {
                            SwitchrAccessibilityService.dispatchMruCommand(MruRuntimeCommand.QuickSwitchPrevious)
                        } else {
                            mruState.quickSwitchTarget?.let { target ->
                                fallbackController.launchApp(target.packageName)
                            }
                        }
                    },
                    onSwitchPackage = { pkg ->
                        if (connectionState.isConnected) {
                            SwitchrAccessibilityService.dispatchMruCommand(
                                MruRuntimeCommand.SwitchToPackage(pkg),
                            )
                        } else {
                            fallbackController.launchApp(pkg)
                        }
                    },
                    onLaunchAdjacentPackage = { pkg ->
                        val result = activityController.launchAppAdjacent(pkg)
                        if (result is LaunchAppResult.NotFound) {
                            lifecycleScope.launch { mruEngine.onPackageRemoved(result.packageName) }
                        }
                    },
                    onTogglePin = { slot, pkg, currentlyPinned ->
                        lifecycleScope.launch {
                            if (currentlyPinned) {
                                mruEngine.unpinApp(slot = slot, packageName = pkg)
                            } else {
                                mruEngine.pinApp(slot = slot, packageName = pkg)
                            }
                        }
                    },
                    onToggleBlacklist = { pkg, currentlyBlacklisted ->
                        lifecycleScope.launch {
                            mruEngine.setPackageBlacklisted(pkg, !currentlyBlacklisted)
                        }
                    },
                    onCycleEdgeExclusion = { pkg, currentMode ->
                        val nextMode = when (currentMode) {
                            EdgeExclusionMode.NONE -> EdgeExclusionMode.LEFT_ONLY
                            EdgeExclusionMode.LEFT_ONLY -> EdgeExclusionMode.RIGHT_ONLY
                            EdgeExclusionMode.RIGHT_ONLY -> EdgeExclusionMode.BOTH
                            EdgeExclusionMode.BOTH -> EdgeExclusionMode.NONE
                        }
                        lifecycleScope.launch {
                            mruEngine.setEdgeExclusion(pkg, nextMode)
                            seedTriggerHubIfDisconnected(mruEngine.state.value)
                        }
                    },
                    onPersistPinnedBinding = { nextBinding ->
                        SwitchrAccessibilityService.updateTriggerConfig {
                            it.copy(
                                leftEdge = it.leftEdge.copy(pinnedSetBinding = nextBinding),
                                rightEdge = it.rightEdge.copy(pinnedSetBinding = nextBinding),
                            )
                        }
                        lifecycleScope.launch {
                            mruEngine.setPinnedSetBinding(nextBinding)
                        }
                    },
                    onToggleLeftOnlyExclusion = { targetPkg ->
                        toggleLeftOnlyExclusion(targetPkg)
                        val nextMode = SwitchrAccessibilityService.triggerConfig.value
                            .exclusionForPackage(targetPkg)
                        lifecycleScope.launch {
                            mruEngine.setEdgeExclusion(targetPkg, nextMode)
                        }
                    },
                    onResetAllTriggerConfig = {
                        SwitchrAccessibilityService.resetTriggerConfig()
                        lifecycleScope.launch {
                            mruEngine.setEdgeExclusions(emptyMap())
                            mruEngine.setPinnedSetBinding(PinnedSetBinding.SHARED)
                        }
                    },
                )
            }
        }
    }

    override fun onResume() {
        super.onResume()
        lifecycleScope.launch {
            val refreshed = mruEngine.refreshBootstrap()
            seedTriggerHubIfDisconnected(refreshed)
        }
        lifecycleScope.launch {
            val iconSnap = iconPackRepository.refreshInstalledPacks()
            syncAccentsIfServiceDisconnected(iconSnap)
        }
        lifecycleScope.launch {
            switcherConfigRepository.hydrate()
        }
    }

    private suspend fun syncAccentsIfServiceDisconnected(snapshot: IconPackRuntimeSnapshot) {
        if (!snapshot.isHydrated) return
        if (SwitchrAccessibilityService.connectionState.value.isConnected) return
        mruEngine.updateAccentColors(snapshot.resolvedAccentsByPackage)
    }

    private fun seedTriggerHubIfDisconnected(snapshot: MruRuntimeSnapshot) {
        if (!snapshot.isHydrated) return
        if (SwitchrAccessibilityService.connectionState.value.isConnected) return
        SwitchrAccessibilityService.updateTriggerConfig { current ->
            if (current.appExclusions == snapshot.edgeExclusions &&
                current.leftEdge.pinnedSetBinding == snapshot.pinnedSetBinding &&
                current.rightEdge.pinnedSetBinding == snapshot.pinnedSetBinding
            ) {
                current
            } else {
                current.copy(
                    appExclusions = snapshot.edgeExclusions,
                    leftEdge = current.leftEdge.copy(pinnedSetBinding = snapshot.pinnedSetBinding),
                    rightEdge = current.rightEdge.copy(pinnedSetBinding = snapshot.pinnedSetBinding),
                )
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

@Composable
private fun MainStatusScreen(
    connectionState: ServiceConnectionState,
    triggerConfig: EdgeTriggerConfig,
    triggerDiagnostics: EdgeTriggerDiagnosticsState,
    mruState: MruRuntimeSnapshot,
    iconPackState: IconPackRuntimeSnapshot,
    iconPackRepository: IconPackRepository<Bitmap>,
    switcherConfig: SwitcherConfig,
    switcherTelemetry: SwitcherTelemetryState,
    onUpdateSwitcherConfig: ((SwitcherConfig) -> SwitcherConfig) -> Unit,
    onResetSwitcherConfig: () -> Unit,
    onResetSwitcherTelemetry: () -> Unit,
    ownPackageName: String,
    onOpenAccessibilitySettings: () -> Unit,
    onOpenUsageAccessSettings: () -> Unit,
    onRefreshBootstrap: () -> Unit,
    onPerformGlobalAction: (SystemGlobalAction) -> Unit,
    onQuickSwitch: () -> Unit,
    onSwitchPackage: (String) -> Unit,
    onLaunchAdjacentPackage: (String) -> Unit,
    onTogglePin: (PinnedSetSlot, String, Boolean) -> Unit,
    onToggleBlacklist: (String, Boolean) -> Unit,
    onCycleEdgeExclusion: (String, EdgeExclusionMode) -> Unit,
    onPersistPinnedBinding: (PinnedSetBinding) -> Unit,
    onToggleLeftOnlyExclusion: (String) -> Unit,
    onResetAllTriggerConfig: () -> Unit,
) {
    val scrollState = rememberScrollState()
    Scaffold { innerPadding ->
        Surface(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding),
        ) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .verticalScroll(scrollState)
                    .padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(16.dp),
            ) {
                Text(
                    text = stringResource(R.string.app_name),
                    style = MaterialTheme.typography.headlineLarge,
                )
                Text(
                    text = stringResource(R.string.main_privacy_badge),
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.primary,
                )

                ServiceStatusCard(
                    connectionState = connectionState,
                    onOpenAccessibilitySettings = onOpenAccessibilitySettings,
                )

                MruAndActionsCard(
                    connectionState = connectionState,
                    mruState = mruState,
                    onOpenUsageAccessSettings = onOpenUsageAccessSettings,
                    onRefreshBootstrap = onRefreshBootstrap,
                    onPerformGlobalAction = onPerformGlobalAction,
                    onQuickSwitch = onQuickSwitch,
                    onSwitchPackage = onSwitchPackage,
                    onLaunchAdjacentPackage = onLaunchAdjacentPackage,
                    onTogglePin = onTogglePin,
                    onToggleBlacklist = onToggleBlacklist,
                    onCycleEdgeExclusion = onCycleEdgeExclusion,
                )

                IconPacksDiagnosticCard(
                    iconPackState = iconPackState,
                    mruState = mruState,
                    iconPackRepository = iconPackRepository,
                )

                SwitcherCalibrationCard(
                    config = switcherConfig,
                    telemetry = switcherTelemetry,
                    onUpdateConfig = onUpdateSwitcherConfig,
                    onResetConfig = onResetSwitcherConfig,
                    onResetTelemetry = onResetSwitcherTelemetry,
                )

                EmpiricalTelemetryCard(diagnostics = triggerDiagnostics)

                CalibrationControlsCard(
                    config = triggerConfig,
                    diagnostics = triggerDiagnostics,
                    ownPackageName = ownPackageName,
                    onPersistPinnedBinding = onPersistPinnedBinding,
                    onToggleLeftOnlyExclusion = onToggleLeftOnlyExclusion,
                    onResetAllTriggerConfig = onResetAllTriggerConfig,
                )

                Spacer(modifier = Modifier.height(8.dp))
            }
        }
    }
}

@Composable
private fun ServiceStatusCard(
    connectionState: ServiceConnectionState,
    onOpenAccessibilitySettings: () -> Unit,
) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(
            containerColor = if (connectionState.isConnected) {
                MaterialTheme.colorScheme.primaryContainer
            } else {
                MaterialTheme.colorScheme.surfaceVariant
            },
        ),
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                text = stringResource(
                    if (connectionState.isConnected) {
                        R.string.main_service_connected
                    } else {
                        R.string.main_service_disconnected
                    },
                ),
                style = MaterialTheme.typography.titleMedium,
            )
            val packageDisplay = connectionState.lastForegroundPackage
                ?: stringResource(R.string.main_last_package_none)
            Text(
                text = stringResource(R.string.main_last_package_label, packageDisplay),
                style = MaterialTheme.typography.bodyMedium,
            )
            Button(
                onClick = onOpenAccessibilitySettings,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(text = stringResource(R.string.main_open_accessibility_settings))
            }
        }
    }
}

@Composable
private fun MruAndActionsCard(
    connectionState: ServiceConnectionState,
    mruState: MruRuntimeSnapshot,
    onOpenUsageAccessSettings: () -> Unit,
    onRefreshBootstrap: () -> Unit,
    onPerformGlobalAction: (SystemGlobalAction) -> Unit,
    onQuickSwitch: () -> Unit,
    onSwitchPackage: (String) -> Unit,
    onLaunchAdjacentPackage: (String) -> Unit,
    onTogglePin: (PinnedSetSlot, String, Boolean) -> Unit,
    onToggleBlacklist: (String, Boolean) -> Unit,
    onCycleEdgeExclusion: (String, EdgeExclusionMode) -> Unit,
) {
    var selectedSlot by remember { mutableStateOf(PinnedSetSlot.SHARED) }
    val activeSlot = when (mruState.pinnedSetBinding) {
        PinnedSetBinding.SHARED -> PinnedSetSlot.SHARED
        PinnedSetBinding.PER_EDGE ->
            if (selectedSlot == PinnedSetSlot.RIGHT) PinnedSetSlot.RIGHT else PinnedSetSlot.LEFT
    }
    val yesLabel = stringResource(R.string.mru_bool_yes)
    val noLabel = stringResource(R.string.mru_bool_no)

    Card(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text(
                text = stringResource(R.string.mru_card_title),
                style = MaterialTheme.typography.titleMedium,
            )
            Text(
                text = stringResource(
                    R.string.mru_status_summary,
                    if (mruState.isHydrated) yesLabel else noLabel,
                    mruState.installedLaunchableCount,
                    mruState.usageStatsPermission.name,
                ),
                style = MaterialTheme.typography.bodySmall,
            )
            if (mruState.isPersistenceDegraded) {
                Text(
                    text = stringResource(R.string.mru_persistence_degraded),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                OutlinedButton(
                    onClick = onOpenUsageAccessSettings,
                    modifier = Modifier.weight(1f),
                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 6.dp),
                ) {
                    Text(
                        text = stringResource(R.string.mru_open_usage_settings),
                        style = MaterialTheme.typography.labelSmall,
                    )
                }
                FilledTonalButton(
                    onClick = onRefreshBootstrap,
                    modifier = Modifier.weight(1f),
                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 6.dp),
                ) {
                    Text(
                        text = stringResource(R.string.mru_rerun_bootstrap),
                        style = MaterialTheme.typography.labelSmall,
                    )
                }
            }

            val quickTarget = mruState.quickSwitchTarget
            Button(
                onClick = onQuickSwitch,
                enabled = quickTarget != null,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(
                    text = if (quickTarget != null) {
                        stringResource(R.string.mru_quick_switch_button, quickTarget.label)
                    } else {
                        stringResource(R.string.mru_quick_switch_none)
                    },
                )
            }

            HorizontalDivider()

            Text(
                text = stringResource(R.string.mru_global_actions_header),
                style = MaterialTheme.typography.labelLarge,
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                listOf(
                    SystemGlobalAction.HOME to R.string.mru_action_home,
                    SystemGlobalAction.BACK to R.string.mru_action_back,
                    SystemGlobalAction.RECENTS to R.string.mru_action_recents,
                    SystemGlobalAction.LOCK_SCREEN to R.string.mru_action_lock,
                ).forEach { (action, labelRes) ->
                    OutlinedButton(
                        onClick = { onPerformGlobalAction(action) },
                        enabled = connectionState.isConnected,
                        modifier = Modifier.weight(1f),
                        contentPadding = PaddingValues(horizontal = 4.dp, vertical = 6.dp),
                    ) {
                        Text(
                            text = stringResource(labelRes),
                            style = MaterialTheme.typography.labelSmall,
                        )
                    }
                }
            }

            HorizontalDivider()

            Text(
                text = stringResource(
                    R.string.mru_pinned_header,
                    activeSlot.name,
                    mruState.leftSwitcherItems.count { it.isPinned },
                    mruState.rightSwitcherItems.count { it.isPinned },
                ),
                style = MaterialTheme.typography.labelLarge,
            )
            if (mruState.pinnedSetBinding == PinnedSetBinding.PER_EDGE) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    SelectableOptionButton(
                        label = stringResource(R.string.mru_slot_left),
                        selected = activeSlot == PinnedSetSlot.LEFT,
                        modifier = Modifier.weight(1f),
                        onClick = { selectedSlot = PinnedSetSlot.LEFT },
                    )
                    SelectableOptionButton(
                        label = stringResource(R.string.mru_slot_right),
                        selected = activeSlot == PinnedSetSlot.RIGHT,
                        modifier = Modifier.weight(1f),
                        onClick = { selectedSlot = PinnedSetSlot.RIGHT },
                    )
                }
            } else {
                SelectableOptionButton(
                    label = stringResource(R.string.mru_slot_shared),
                    selected = true,
                    modifier = Modifier.fillMaxWidth(),
                    onClick = { selectedSlot = PinnedSetSlot.SHARED },
                )
            }

            val leftPreview = mruState.itemsForEdge(EdgeSide.LEFT)
                .take(4)
                .joinToString(", ") { it.label }
                .ifEmpty { stringResource(R.string.spike_value_none) }
            val rightPreview = mruState.itemsForEdge(EdgeSide.RIGHT)
                .take(4)
                .joinToString(", ") { it.label }
                .ifEmpty { stringResource(R.string.spike_value_none) }

            Text(
                text = stringResource(
                    R.string.mru_switcher_preview_line,
                    EdgeSide.LEFT.name,
                    mruState.leftSwitcherItems.size,
                    leftPreview,
                ),
                style = MaterialTheme.typography.bodySmall,
            )
            Text(
                text = stringResource(
                    R.string.mru_switcher_preview_line,
                    EdgeSide.RIGHT.name,
                    mruState.rightSwitcherItems.size,
                    rightPreview,
                ),
                style = MaterialTheme.typography.bodySmall,
            )

            HorizontalDivider()

            Text(
                text = stringResource(R.string.mru_recent_apps_header),
                style = MaterialTheme.typography.labelLarge,
            )

            val recentPreview = mruState.mruHistory.take(5)
            if (recentPreview.isEmpty()) {
                Text(
                    text = stringResource(R.string.mru_recent_none),
                    style = MaterialTheme.typography.bodySmall,
                )
            } else {
                val slotPinnedPackages = mruState.pinnedApps.itemsForSlot(activeSlot)
                    .map { it.packageName }
                    .toSet()
                recentPreview.forEach { entry ->
                    val pkg = entry.packageName
                    val isPinned = pkg in slotPinnedPackages
                    val isBlacklisted = pkg in mruState.blacklistedPackages
                    val exclMode = mruState.edgeExclusions[pkg] ?: EdgeExclusionMode.NONE
                    val displayLabel = mruState.leftSwitcherItems.firstOrNull { it.packageName == pkg }?.label
                        ?: mruState.rightSwitcherItems.firstOrNull { it.packageName == pkg }?.label
                        ?: pkg

                    Surface(
                        modifier = Modifier.fillMaxWidth(),
                        color = MaterialTheme.colorScheme.surfaceVariant,
                        shape = MaterialTheme.shapes.small,
                    ) {
                        Column(
                            modifier = Modifier.padding(10.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            Text(
                                text = stringResource(R.string.mru_app_row_title, displayLabel, pkg),
                                style = MaterialTheme.typography.bodySmall,
                            )
                            Text(
                                text = stringResource(
                                    R.string.mru_app_row_meta,
                                    if (isPinned) yesLabel else noLabel,
                                    if (isBlacklisted) yesLabel else noLabel,
                                    exclMode.name,
                                ),
                                style = MaterialTheme.typography.labelSmall,
                            )
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                OutlinedButton(
                                    onClick = { onSwitchPackage(pkg) },
                                    modifier = Modifier.weight(1f),
                                    contentPadding = PaddingValues(horizontal = 4.dp, vertical = 4.dp),
                                ) {
                                    Text(
                                        text = stringResource(R.string.mru_btn_switch),
                                        style = MaterialTheme.typography.labelSmall,
                                    )
                                }
                                OutlinedButton(
                                    onClick = { onLaunchAdjacentPackage(pkg) },
                                    modifier = Modifier.weight(1f),
                                    contentPadding = PaddingValues(horizontal = 4.dp, vertical = 4.dp),
                                ) {
                                    Text(
                                        text = stringResource(R.string.mru_btn_adjacent),
                                        style = MaterialTheme.typography.labelSmall,
                                    )
                                }
                                OutlinedButton(
                                    onClick = { onTogglePin(activeSlot, pkg, isPinned) },
                                    modifier = Modifier.weight(1f),
                                    contentPadding = PaddingValues(horizontal = 4.dp, vertical = 4.dp),
                                ) {
                                    Text(
                                        text = stringResource(
                                            if (isPinned) R.string.mru_btn_unpin else R.string.mru_btn_pin,
                                        ),
                                        style = MaterialTheme.typography.labelSmall,
                                    )
                                }
                            }
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                OutlinedButton(
                                    onClick = { onToggleBlacklist(pkg, isBlacklisted) },
                                    modifier = Modifier.weight(1f),
                                    contentPadding = PaddingValues(horizontal = 4.dp, vertical = 4.dp),
                                ) {
                                    Text(
                                        text = stringResource(
                                            if (isBlacklisted) R.string.mru_btn_unblacklist else R.string.mru_btn_blacklist,
                                        ),
                                        style = MaterialTheme.typography.labelSmall,
                                    )
                                }
                                OutlinedButton(
                                    onClick = { onCycleEdgeExclusion(pkg, exclMode) },
                                    modifier = Modifier.weight(1f),
                                    contentPadding = PaddingValues(horizontal = 4.dp, vertical = 4.dp),
                                ) {
                                    Text(
                                        text = stringResource(R.string.mru_btn_cycle_5a, exclMode.name),
                                        style = MaterialTheme.typography.labelSmall,
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

private data class PreviewAppTarget(
    val packageName: String,
    val activityName: String?,
    val label: String,
    val component: NormalizedComponent,
)

@Composable
private fun IconPacksDiagnosticCard(
    iconPackState: IconPackRuntimeSnapshot,
    mruState: MruRuntimeSnapshot,
    iconPackRepository: IconPackRepository<Bitmap>,
) {
    val coroutineScope = rememberCoroutineScope()
    val yesLabel = stringResource(R.string.mru_bool_yes)
    val noLabel = stringResource(R.string.mru_bool_no)
    val systemDefaultLabel = stringResource(R.string.iconpack_system_default)
    val notCheckedLabel = stringResource(R.string.iconpack_peek_none)

    var previewRefreshNonce by remember { mutableIntStateOf(0) }
    var resolvedIcons by remember { mutableStateOf<Map<String, CachedAppIcon<Bitmap>>>(emptyMap()) }
    var lastPeekStatus by remember { mutableStateOf<Pair<Int, Int>?>(null) }
    var pickerTarget by remember { mutableStateOf<PreviewAppTarget?>(null) }
    var searchQuery by remember { mutableStateOf("") }
    var searchResults by remember { mutableStateOf<List<String>>(emptyList()) }

    val previewTargets = remember(mruState.leftSwitcherItems, mruState.rightSwitcherItems, mruState.mruHistory) {
        val seen = LinkedHashSet<String>()
        val targets = ArrayList<PreviewAppTarget>(6)
        val orderedItems = mruState.leftSwitcherItems + mruState.rightSwitcherItems
        for (item in orderedItems) {
            if (seen.add(item.packageName)) {
                val act = item.activityName ?: "${item.packageName}.MainActivity"
                val comp = runCatching { NormalizedComponent(item.packageName, act) }.getOrNull() ?: continue
                targets += PreviewAppTarget(
                    packageName = item.packageName,
                    activityName = item.activityName,
                    label = item.label,
                    component = comp,
                )
                if (targets.size >= 6) break
            }
        }
        if (targets.size < 6) {
            for (entry in mruState.mruHistory) {
                if (seen.add(entry.packageName)) {
                    val act = entry.activityName ?: "${entry.packageName}.MainActivity"
                    val comp = runCatching { NormalizedComponent(entry.packageName, act) }.getOrNull() ?: continue
                    targets += PreviewAppTarget(
                        packageName = entry.packageName,
                        activityName = entry.activityName,
                        label = entry.packageName,
                        component = comp,
                    )
                    if (targets.size >= 6) break
                }
            }
        }
        targets
    }

    val structuralKeys = remember(previewTargets) {
        previewTargets.map { it.packageName to it.activityName }
    }

    LaunchedEffect(
        structuralKeys,
        iconPackState.activePackPackageName,
        iconPackState.activePackInfo?.versionCode,
        iconPackState.themedMonochromeFallback,
        iconPackState.activeMonochromePalette,
        iconPackState.overrides,
        previewRefreshNonce,
    ) {
        if (previewTargets.isEmpty()) {
            resolvedIcons = emptyMap()
        } else {
            val resolvedMap = LinkedHashMap<String, CachedAppIcon<Bitmap>>(previewTargets.size)
            for (target in previewTargets) {
                iconPackRepository.resolveAppIcon(target.packageName, target.activityName)?.let { cached ->
                    resolvedMap[target.packageName] = cached
                }
            }
            resolvedIcons = resolvedMap
        }
    }

    LaunchedEffect(pickerTarget, iconPackState.activePackPackageName, searchQuery) {
        val activePack = iconPackState.activePackPackageName
        if (pickerTarget != null && activePack != null) {
            searchResults = iconPackRepository.searchActivePackDrawables(searchQuery, limit = 40)
        } else {
            searchResults = emptyList()
        }
    }

    val activePackLabel = iconPackState.activePackInfo?.let { "${it.label} (${it.packageName})" }
        ?: iconPackState.activePackPackageName
        ?: systemDefaultLabel

    Card(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text(
                text = stringResource(R.string.iconpack_card_title),
                style = MaterialTheme.typography.titleMedium,
            )
            Text(
                text = stringResource(
                    R.string.iconpack_status_summary,
                    if (iconPackState.isHydrated) yesLabel else noLabel,
                    iconPackState.installedPacks.size,
                    activePackLabel,
                ),
                style = MaterialTheme.typography.bodySmall,
            )
            if (iconPackState.isPersistenceDegraded) {
                Text(
                    text = stringResource(R.string.iconpack_persistence_degraded),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )
            }

            OutlinedButton(
                onClick = {
                    coroutineScope.launch {
                        iconPackRepository.refreshInstalledPacks()
                        previewRefreshNonce++
                    }
                },
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(text = stringResource(R.string.iconpack_rescan_packs))
            }

            SelectableOptionButton(
                label = systemDefaultLabel,
                selected = iconPackState.activePackPackageName == null,
                modifier = Modifier.fillMaxWidth(),
                onClick = {
                    coroutineScope.launch {
                        iconPackRepository.setActiveIconPack(null)
                    }
                },
            )

            iconPackState.installedPacks.forEach { pack ->
                SelectableOptionButton(
                    label = "${pack.label} (${pack.packageName})",
                    selected = iconPackState.activePackPackageName == pack.packageName,
                    modifier = Modifier.fillMaxWidth(),
                    onClick = {
                        coroutineScope.launch {
                            iconPackRepository.setActiveIconPack(pack.packageName)
                        }
                    },
                )
            }

            SwitchRow(
                label = stringResource(R.string.iconpack_monochrome_toggle),
                checked = iconPackState.themedMonochromeFallback,
                onCheckedChange = { enabled ->
                    coroutineScope.launch {
                        iconPackRepository.setThemedMonochromeFallback(enabled)
                    }
                },
            )

            Text(
                text = stringResource(
                    R.string.iconpack_appfilter_summary,
                    iconPackState.activeFilterXmlOrigin.name,
                    iconPackState.activeFilterItemCount,
                    iconPackState.activeFilterCalendarCount,
                    iconPackState.activeFilterBackCount,
                    if (iconPackState.hasActiveMask) yesLabel else noLabel,
                    if (iconPackState.hasActiveUpon) yesLabel else noLabel,
                    iconPackState.activeScaleFactor,
                    iconPackState.searchableDrawableCount,
                ),
                style = MaterialTheme.typography.bodySmall,
            )

            val metrics = iconPackState.cacheMetrics
            Text(
                text = stringResource(
                    R.string.iconpack_cache_summary,
                    metrics.ramHits,
                    metrics.ramMisses,
                    metrics.ramEvictions,
                    metrics.ramEntries,
                    metrics.ramBytes / 1024L,
                    metrics.diskHits,
                    metrics.diskMisses,
                    metrics.diskWrites,
                    metrics.diskCorruptRecovered,
                ),
                style = MaterialTheme.typography.bodySmall,
            )

            val peekDisplay = lastPeekStatus?.let { (hits, total) ->
                stringResource(R.string.iconpack_peek_ok, hits, total)
            } ?: notCheckedLabel
            Text(
                text = stringResource(
                    R.string.iconpack_ui_io_summary,
                    metrics.uiThreadIoViolations,
                    peekDisplay,
                ),
                style = MaterialTheme.typography.bodySmall,
            )

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                OutlinedButton(
                    onClick = {
                        coroutineScope.launch {
                            iconPackRepository.evictMemoryCacheOnly()
                            previewRefreshNonce++
                        }
                    },
                    modifier = Modifier.weight(1f),
                    contentPadding = PaddingValues(horizontal = 6.dp, vertical = 6.dp),
                ) {
                    Text(
                        text = stringResource(R.string.iconpack_evict_ram_only),
                        style = MaterialTheme.typography.labelSmall,
                    )
                }
                OutlinedButton(
                    onClick = {
                        coroutineScope.launch {
                            iconPackRepository.clearCaches()
                            previewRefreshNonce++
                        }
                    },
                    modifier = Modifier.weight(1f),
                    contentPadding = PaddingValues(horizontal = 6.dp, vertical = 6.dp),
                ) {
                    Text(
                        text = stringResource(R.string.iconpack_clear_ram_disk),
                        style = MaterialTheme.typography.labelSmall,
                    )
                }
            }

            FilledTonalButton(
                onClick = {
                    var ramHits = 0
                    for (target in previewTargets) {
                        if (iconPackRepository.peekMemoryIcon(target.packageName, target.activityName) != null) {
                            ramHits++
                        }
                    }
                    lastPeekStatus = ramHits to previewTargets.size
                },
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(text = stringResource(R.string.iconpack_verify_zero_io))
            }

            HorizontalDivider()

            Text(
                text = stringResource(R.string.iconpack_preview_header),
                style = MaterialTheme.typography.labelLarge,
            )

            if (previewTargets.isEmpty()) {
                Text(
                    text = stringResource(R.string.iconpack_preview_empty),
                    style = MaterialTheme.typography.bodySmall,
                )
            } else {
                previewTargets.forEach { target ->
                    val cached = resolvedIcons[target.packageName]
                    val accentHex = cached?.let { String.format(Locale.US, "#%08X", it.accentColorArgb) }
                        ?: stringResource(R.string.spike_value_none)
                    val fallbackSuffix = if (cached?.overrideFallbackActive == true) {
                        stringResource(R.string.iconpack_override_fallback_suffix)
                    } else {
                        ""
                    }

                    Surface(
                        modifier = Modifier.fillMaxWidth(),
                        color = MaterialTheme.colorScheme.surfaceVariant,
                        shape = MaterialTheme.shapes.small,
                    ) {
                        Column(
                            modifier = Modifier.padding(10.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(10.dp),
                            ) {
                                val boxBg = cached?.let { Color(it.accentColorArgb).copy(alpha = 0.25f) }
                                    ?: MaterialTheme.colorScheme.surface
                                Box(
                                    modifier = Modifier
                                        .size(48.dp)
                                        .background(boxBg, RoundedCornerShape(12.dp))
                                        .padding(6.dp),
                                    contentAlignment = Alignment.Center,
                                ) {
                                    if (cached != null) {
                                        Image(
                                            bitmap = cached.bitmap.asImageBitmap(),
                                            contentDescription = target.label,
                                            modifier = Modifier.fillMaxSize(),
                                        )
                                    }
                                }
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = stringResource(
                                            R.string.mru_app_row_title,
                                            target.label,
                                            target.packageName,
                                        ),
                                        style = MaterialTheme.typography.bodySmall,
                                    )
                                    Text(
                                        text = stringResource(
                                            R.string.iconpack_preview_row_meta,
                                            cached?.resolutionOrigin?.name ?: notCheckedLabel,
                                            cached?.cacheTier?.name ?: notCheckedLabel,
                                            accentHex,
                                            fallbackSuffix,
                                        ),
                                        style = MaterialTheme.typography.labelSmall,
                                    )
                                }
                            }
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                OutlinedButton(
                                    onClick = {
                                        searchQuery = ""
                                        pickerTarget = target
                                    },
                                    enabled = iconPackState.activePackPackageName != null,
                                    modifier = Modifier.weight(1f),
                                    contentPadding = PaddingValues(horizontal = 4.dp, vertical = 4.dp),
                                ) {
                                    Text(
                                        text = stringResource(R.string.iconpack_btn_pick_override),
                                        style = MaterialTheme.typography.labelSmall,
                                    )
                                }
                                OutlinedButton(
                                    onClick = {
                                        coroutineScope.launch {
                                            iconPackRepository.setAppOverride(
                                                component = target.component,
                                                override = AppIconOverride.ForceSystemDefault,
                                            )
                                        }
                                    },
                                    modifier = Modifier.weight(1f),
                                    contentPadding = PaddingValues(horizontal = 4.dp, vertical = 4.dp),
                                ) {
                                    Text(
                                        text = stringResource(R.string.iconpack_btn_force_system),
                                        style = MaterialTheme.typography.labelSmall,
                                    )
                                }
                                OutlinedButton(
                                    onClick = {
                                        coroutineScope.launch {
                                            iconPackRepository.clearAppOverride(target.component)
                                        }
                                    },
                                    enabled = target.component in iconPackState.overrides,
                                    modifier = Modifier.weight(1f),
                                    contentPadding = PaddingValues(horizontal = 4.dp, vertical = 4.dp),
                                ) {
                                    Text(
                                        text = stringResource(R.string.iconpack_btn_clear_override),
                                        style = MaterialTheme.typography.labelSmall,
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    val currentPickerTarget = pickerTarget
    val activePack = iconPackState.activePackPackageName
    if (currentPickerTarget != null && activePack != null) {
        AlertDialog(
            onDismissRequest = { pickerTarget = null },
            title = {
                Text(text = stringResource(R.string.iconpack_picker_title, currentPickerTarget.label))
            },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        value = searchQuery,
                        onValueChange = { searchQuery = it },
                        label = { Text(text = stringResource(R.string.iconpack_picker_search_label)) },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    if (searchResults.isEmpty()) {
                        Text(
                            text = stringResource(R.string.iconpack_picker_empty),
                            style = MaterialTheme.typography.bodySmall,
                        )
                    } else {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(max = 260.dp)
                                .verticalScroll(rememberScrollState()),
                            verticalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            searchResults.forEach { drawableName ->
                                OutlinedButton(
                                    onClick = {
                                        val selectedTarget = currentPickerTarget
                                        pickerTarget = null
                                        coroutineScope.launch {
                                            iconPackRepository.setAppOverride(
                                                component = selectedTarget.component,
                                                override = AppIconOverride.CustomPackDrawable(
                                                    packPackageName = activePack,
                                                    drawableName = drawableName,
                                                ),
                                            )
                                        }
                                    },
                                    modifier = Modifier.fillMaxWidth(),
                                ) {
                                    Text(text = drawableName, style = MaterialTheme.typography.bodySmall)
                                }
                            }
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { pickerTarget = null }) {
                    Text(text = stringResource(R.string.iconpack_picker_close))
                }
            },
        )
    }
}

@Composable
private fun EmpiricalTelemetryCard(diagnostics: EdgeTriggerDiagnosticsState) {
    val noneLabel = stringResource(R.string.spike_value_none)

    Card(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                text = stringResource(R.string.spike_telemetry_title),
                style = MaterialTheme.typography.titleMedium,
            )
            Text(
                text = stringResource(
                    R.string.spike_orientation_bounds,
                    diagnostics.orientation.name,
                    diagnostics.screenBounds.width,
                    diagnostics.screenBounds.height,
                    diagnostics.screenBounds.left,
                    diagnostics.screenBounds.top,
                ),
                style = MaterialTheme.typography.bodySmall,
            )
            Text(
                text = stringResource(
                    R.string.spike_foreground_active,
                    diagnostics.foregroundAppPackage ?: noneLabel,
                ),
                style = MaterialTheme.typography.bodySmall,
            )
            Text(
                text = stringResource(
                    R.string.spike_foreground_external,
                    diagnostics.lastExternalForegroundPackage ?: noneLabel,
                ),
                style = MaterialTheme.typography.bodySmall,
            )
            Text(
                text = stringResource(
                    R.string.spike_exclusion_active,
                    diagnostics.activeExclusionMode.name,
                ),
                style = MaterialTheme.typography.bodySmall,
            )

            val imeBounds = diagnostics.imeBounds
            Text(
                text = if (diagnostics.isImeVisible && imeBounds != null) {
                    stringResource(
                        R.string.spike_ime_visible,
                        imeBounds.left,
                        imeBounds.top,
                        imeBounds.right,
                        imeBounds.bottom,
                        diagnostics.imeBackGapDp,
                    )
                } else {
                    stringResource(R.string.spike_ime_hidden, diagnostics.imeBackGapDp)
                },
                style = MaterialTheme.typography.bodySmall,
            )
            Text(
                text = stringResource(
                    if (diagnostics.isFullscreen) {
                        R.string.spike_fullscreen_yes
                    } else {
                        R.string.spike_fullscreen_no
                    },
                ),
                style = MaterialTheme.typography.bodySmall,
            )
            Text(
                text = if (diagnostics.coexistenceMode == BackCoexistenceMode.STANDARD_200DP_CAP) {
                    stringResource(
                        R.string.spike_hybrid_coexistence_status,
                        stringResource(R.string.spike_mode_standard_label),
                    )
                } else {
                    stringResource(
                        R.string.spike_hybrid_coexistence_extended_status,
                        stringResource(R.string.spike_mode_extended_label),
                        diagnostics.extendedBackDelegationMode.name,
                    )
                },
                style = MaterialTheme.typography.bodySmall,
            )

            HorizontalDivider()

            StripStatusText(strip = diagnostics.leftStrip)
            StripStatusText(strip = diagnostics.rightStrip)

            HorizontalDivider()

            Text(
                text = stringResource(
                    R.string.spike_swipe_counters,
                    diagnostics.totalCapturedSwipes,
                    diagnostics.leftCapturedSwipes,
                    diagnostics.rightCapturedSwipes,
                    diagnostics.delegatedBackSwipes,
                ),
                style = MaterialTheme.typography.bodyMedium,
            )

            val lastSwipe = diagnostics.lastSwipe
            Text(
                text = if (lastSwipe != null) {
                    stringResource(
                        R.string.spike_last_swipe_detail,
                        lastSwipe.sequenceId,
                        lastSwipe.targetZone.name,
                        lastSwipe.edge.name,
                        lastSwipe.role.name,
                        lastSwipe.verticalZone.name,
                        lastSwipe.touchYRatioInScreen,
                        lastSwipe.touchYRatioInStrip,
                        lastSwipe.durationMs,
                    )
                } else {
                    stringResource(R.string.spike_last_swipe_none)
                },
                style = MaterialTheme.typography.bodySmall,
            )

            if (diagnostics.recentSwipes.isNotEmpty()) {
                Text(
                    text = stringResource(R.string.spike_recent_swipes_header),
                    style = MaterialTheme.typography.labelMedium,
                )
                diagnostics.recentSwipes.forEach { swipe ->
                    Text(
                        text = stringResource(
                            R.string.spike_recent_swipe_row,
                            swipe.sequenceId,
                            swipe.targetZone.name,
                            swipe.edge.name,
                            swipe.verticalZone.name,
                            swipe.touchYRatioInScreen,
                            swipe.durationMs,
                        ),
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
            }

            OutlinedButton(
                onClick = { SwitchrAccessibilityService.resetSwipeTelemetry() },
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(text = stringResource(R.string.spike_reset_swipes))
            }
        }
    }
}

@Composable
private fun StripStatusText(strip: EdgeStripRuntimeState) {
    val text = when {
        strip.isVisible && strip.isSwitcherActive -> {
            val shiftedSuffix = if (strip.isShiftedByIme) {
                stringResource(R.string.spike_strip_ime_shifted)
            } else {
                ""
            }
            val backSuffix = if (strip.delegatedBackZones.isNotEmpty()) {
                stringResource(R.string.spike_strip_back_zones_suffix, strip.delegatedBackZones.size)
            } else {
                ""
            }
            stringResource(
                R.string.spike_strip_visible,
                strip.edge.name,
                strip.role.name,
                strip.pinnedSetSlot.name,
                strip.bounds.left,
                strip.bounds.top,
                strip.bounds.right,
                strip.bounds.bottom,
                strip.effectiveTopRatio,
                strip.effectiveBottomRatio,
                strip.effectiveHeightDp,
                shiftedSuffix,
                backSuffix,
            )
        }

        strip.isVisible -> {
            stringResource(
                R.string.spike_strip_back_only_ime,
                strip.edge.name,
                strip.suppressionReason.name,
                strip.windowBounds.left,
                strip.windowBounds.top,
                strip.windowBounds.right,
                strip.windowBounds.bottom,
            )
        }

        else -> {
            stringResource(
                R.string.spike_strip_suppressed,
                strip.edge.name,
                strip.role.name,
                strip.pinnedSetSlot.name,
                strip.suppressionReason.name,
            )
        }
    }
    Text(text = text, style = MaterialTheme.typography.bodySmall)
}

@Composable
private fun CalibrationControlsCard(
    config: EdgeTriggerConfig,
    diagnostics: EdgeTriggerDiagnosticsState,
    ownPackageName: String,
    onPersistPinnedBinding: (PinnedSetBinding) -> Unit,
    onToggleLeftOnlyExclusion: (String) -> Unit,
    onResetAllTriggerConfig: () -> Unit,
) {
    var editingOrientation by remember { mutableStateOf(ScreenOrientation.PORTRAIT) }
    val activeProfile = config.profileFor(editingOrientation)
    val updateActiveProfile: ((OrientationTriggerProfile) -> OrientationTriggerProfile) -> Unit = { transform ->
        SwitchrAccessibilityService.updateTriggerConfig { current ->
            if (editingOrientation == ScreenOrientation.PORTRAIT) {
                current.copy(portraitProfile = transform(current.portraitProfile))
            } else {
                current.copy(landscapeProfile = transform(current.landscapeProfile))
            }
        }
    }

    Card(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(
                text = stringResource(R.string.spike_controls_title),
                style = MaterialTheme.typography.titleMedium,
            )

            SwitchRow(
                label = stringResource(R.string.spike_diagnostic_overlay_toggle),
                checked = config.diagnosticOverlayVisible,
                onCheckedChange = { checked ->
                    SwitchrAccessibilityService.updateTriggerConfig {
                        it.copy(diagnosticOverlayVisible = checked)
                    }
                },
            )

            HorizontalDivider()

            Text(
                text = stringResource(R.string.spike_coexistence_section),
                style = MaterialTheme.typography.labelLarge,
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                SelectableOptionButton(
                    label = stringResource(R.string.spike_mode_standard_label),
                    selected = config.coexistenceMode == BackCoexistenceMode.STANDARD_200DP_CAP,
                    modifier = Modifier.weight(1f),
                    onClick = {
                        SwitchrAccessibilityService.updateTriggerConfig {
                            it.copy(coexistenceMode = BackCoexistenceMode.STANDARD_200DP_CAP)
                        }
                    },
                )
                SelectableOptionButton(
                    label = stringResource(R.string.spike_mode_extended_label),
                    selected = config.coexistenceMode == BackCoexistenceMode.EXTENDED_ABOVE_200DP,
                    modifier = Modifier.weight(1f),
                    onClick = {
                        SwitchrAccessibilityService.updateTriggerConfig {
                            it.copy(coexistenceMode = BackCoexistenceMode.EXTENDED_ABOVE_200DP)
                        }
                    },
                )
            }

            if (config.coexistenceMode == BackCoexistenceMode.EXTENDED_ABOVE_200DP) {
                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    color = MaterialTheme.colorScheme.secondaryContainer,
                    shape = MaterialTheme.shapes.small,
                ) {
                    Text(
                        text = stringResource(R.string.spike_extended_adb_guide),
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.padding(12.dp),
                    )
                }

                Text(
                    text = stringResource(R.string.spike_extended_back_delegation_section),
                    style = MaterialTheme.typography.labelLarge,
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    listOf(
                        ExtendedBackDelegationMode.OFF to R.string.spike_back_delegation_off,
                        ExtendedBackDelegationMode.LEFT_ONLY to R.string.spike_back_delegation_left,
                        ExtendedBackDelegationMode.RIGHT_ONLY to R.string.spike_back_delegation_right,
                        ExtendedBackDelegationMode.BOTH_EDGES to R.string.spike_back_delegation_both,
                    ).forEach { (mode, labelRes) ->
                        SelectableOptionButton(
                            label = stringResource(labelRes),
                            selected = config.extendedBackDelegationMode == mode,
                            modifier = Modifier.weight(1f),
                            onClick = {
                                SwitchrAccessibilityService.updateTriggerConfig {
                                    it.copy(extendedBackDelegationMode = mode)
                                }
                            },
                        )
                    }
                }
            }

            SwitchRow(
                label = stringResource(R.string.spike_system_gesture_exclusion_toggle),
                checked = config.requestSystemGestureExclusion,
                onCheckedChange = { checked ->
                    SwitchrAccessibilityService.updateTriggerConfig {
                        it.copy(requestSystemGestureExclusion = checked)
                    }
                },
            )

            HorizontalDivider()

            Text(
                text = stringResource(R.string.spike_geometry_section),
                style = MaterialTheme.typography.labelLarge,
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                SelectableOptionButton(
                    label = stringResource(R.string.spike_profile_portrait),
                    selected = editingOrientation == ScreenOrientation.PORTRAIT,
                    modifier = Modifier.weight(1f),
                    onClick = { editingOrientation = ScreenOrientation.PORTRAIT },
                )
                SelectableOptionButton(
                    label = stringResource(R.string.spike_profile_landscape),
                    selected = editingOrientation == ScreenOrientation.LANDSCAPE,
                    modifier = Modifier.weight(1f),
                    onClick = { editingOrientation = ScreenOrientation.LANDSCAPE },
                )
            }

            val liveStrip = if (editingOrientation == diagnostics.orientation) {
                diagnostics.leftStrip.takeIf { it.isVisible }
                    ?: diagnostics.rightStrip.takeIf { it.isVisible }
            } else {
                null
            }
            val topOffsetPct = (activeProfile.topOffsetFraction * 100f).roundToInt()
            Text(
                text = if (liveStrip != null) {
                    stringResource(
                        R.string.spike_slider_top_offset_live,
                        topOffsetPct,
                        liveStrip.effectiveTopRatio,
                        liveStrip.effectiveBottomRatio,
                        liveStrip.effectiveHeightDp,
                    )
                } else {
                    stringResource(R.string.spike_slider_top_offset, topOffsetPct)
                },
                style = MaterialTheme.typography.bodySmall,
            )
            Slider(
                value = activeProfile.topOffsetFraction,
                onValueChange = { value ->
                    val clamped = value.coerceIn(0f, OrientationTriggerProfile.MAX_TOP_OFFSET_FRACTION)
                    updateActiveProfile { it.copy(topOffsetFraction = clamped) }
                },
                valueRange = 0f..OrientationTriggerProfile.MAX_TOP_OFFSET_FRACTION,
            )

            if (config.coexistenceMode == BackCoexistenceMode.STANDARD_200DP_CAP) {
                Text(
                    text = stringResource(R.string.spike_slider_standard_height, activeProfile.standardHeightDp),
                    style = MaterialTheme.typography.bodySmall,
                )
                Slider(
                    value = activeProfile.standardHeightDp.toFloat(),
                    onValueChange = { value ->
                        val dp = value.roundToInt().coerceIn(
                            OrientationTriggerProfile.MIN_STANDARD_HEIGHT_DP,
                            OrientationTriggerProfile.MAX_STANDARD_HEIGHT_DP,
                        )
                        updateActiveProfile { it.copy(standardHeightDp = dp) }
                    },
                    valueRange = OrientationTriggerProfile.MIN_STANDARD_HEIGHT_DP.toFloat()..
                        OrientationTriggerProfile.MAX_STANDARD_HEIGHT_DP.toFloat(),
                )
            } else {
                val extendedPct = (activeProfile.extendedHeightFraction * 100f).roundToInt()
                Text(
                    text = stringResource(R.string.spike_slider_extended_height, extendedPct),
                    style = MaterialTheme.typography.bodySmall,
                )
                Slider(
                    value = activeProfile.extendedHeightFraction.coerceIn(0.15f, 1.0f),
                    onValueChange = { value ->
                        val fraction = value.coerceIn(0.15f, 1.0f)
                        updateActiveProfile { it.copy(extendedHeightFraction = fraction) }
                    },
                    valueRange = 0.15f..1.0f,
                )
            }

            Text(
                text = stringResource(R.string.spike_slider_thickness, activeProfile.thicknessDp),
                style = MaterialTheme.typography.bodySmall,
            )
            Slider(
                value = activeProfile.thicknessDp.toFloat(),
                onValueChange = { value ->
                    val dp = value.roundToInt().coerceIn(
                        OrientationTriggerProfile.MIN_THICKNESS_DP,
                        OrientationTriggerProfile.MAX_THICKNESS_DP,
                    )
                    updateActiveProfile { it.copy(thicknessDp = dp) }
                },
                valueRange = OrientationTriggerProfile.MIN_THICKNESS_DP.toFloat()..
                    OrientationTriggerProfile.MAX_THICKNESS_DP.toFloat(),
            )

            HorizontalDivider()

            Text(
                text = stringResource(R.string.spike_ime_policy_section),
                style = MaterialTheme.typography.labelLarge,
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                listOf(
                    ImeBehavior.TRIM_ABOVE_IME to R.string.spike_ime_trim,
                    ImeBehavior.HIDE to R.string.spike_ime_hide,
                    ImeBehavior.DISABLED to R.string.spike_ime_disabled,
                ).forEach { (behavior, labelRes) ->
                    SelectableOptionButton(
                        label = stringResource(labelRes),
                        selected = config.imeBehavior == behavior,
                        modifier = Modifier.weight(1f),
                        onClick = {
                            SwitchrAccessibilityService.updateTriggerConfig {
                                it.copy(imeBehavior = behavior)
                            }
                        },
                    )
                }
            }

            Text(
                text = stringResource(R.string.spike_slider_ime_gap, config.imeBackGapDp),
                style = MaterialTheme.typography.bodySmall,
            )
            Slider(
                value = config.imeBackGapDp.coerceIn(0, 180).toFloat(),
                onValueChange = { value ->
                    val gapDp = value.roundToInt().coerceIn(0, 180)
                    SwitchrAccessibilityService.updateTriggerConfig {
                        it.copy(imeBackGapDp = gapDp)
                    }
                },
                valueRange = 0f..180f,
            )

            HorizontalDivider()

            Text(
                text = stringResource(R.string.spike_edge_roles_section),
                style = MaterialTheme.typography.labelLarge,
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                val binding = config.leftEdge.pinnedSetBinding
                SelectableOptionButton(
                    label = stringResource(R.string.spike_preset_both_slide),
                    selected = config.leftEdge.role == EdgeRole.SLIDE &&
                        config.rightEdge.role == EdgeRole.SLIDE,
                    modifier = Modifier.weight(1f),
                    onClick = {
                        SwitchrAccessibilityService.updateTriggerConfig {
                            it.copy(
                                leftEdge = EdgeBehaviorConfig(EdgeRole.SLIDE, binding),
                                rightEdge = EdgeBehaviorConfig(EdgeRole.SLIDE, binding),
                            )
                        }
                    },
                )
                SelectableOptionButton(
                    label = stringResource(R.string.spike_preset_left_slidebar),
                    selected = config.leftEdge.role == EdgeRole.SLIDEBAR &&
                        config.rightEdge.role == EdgeRole.SLIDE,
                    modifier = Modifier.weight(1f),
                    onClick = {
                        SwitchrAccessibilityService.updateTriggerConfig {
                            it.copy(
                                leftEdge = EdgeBehaviorConfig(EdgeRole.SLIDEBAR, binding),
                                rightEdge = EdgeBehaviorConfig(EdgeRole.SLIDE, binding),
                            )
                        }
                    },
                )
                SelectableOptionButton(
                    label = stringResource(R.string.spike_preset_right_only),
                    selected = config.leftEdge.role == EdgeRole.DISABLED &&
                        config.rightEdge.role == EdgeRole.SLIDE,
                    modifier = Modifier.weight(1f),
                    onClick = {
                        SwitchrAccessibilityService.updateTriggerConfig {
                            it.copy(
                                leftEdge = EdgeBehaviorConfig(EdgeRole.DISABLED, binding),
                                rightEdge = EdgeBehaviorConfig(EdgeRole.SLIDE, binding),
                            )
                        }
                    },
                )
            }

            SwitchRow(
                label = stringResource(R.string.spike_pinned_binding_toggle),
                checked = config.leftEdge.pinnedSetBinding == PinnedSetBinding.PER_EDGE,
                onCheckedChange = { perEdge ->
                    val nextBinding = if (perEdge) PinnedSetBinding.PER_EDGE else PinnedSetBinding.SHARED
                    onPersistPinnedBinding(nextBinding)
                },
            )

            SwitchRow(
                label = stringResource(R.string.spike_auto_hide_fullscreen_toggle),
                checked = config.autoHideInFullscreen,
                onCheckedChange = { checked ->
                    SwitchrAccessibilityService.updateTriggerConfig {
                        it.copy(autoHideInFullscreen = checked)
                    }
                },
            )

            SwitchRow(
                label = stringResource(R.string.spike_auto_pause_landscape_toggle),
                checked = config.autoPauseInLandscape,
                onCheckedChange = { checked ->
                    SwitchrAccessibilityService.updateTriggerConfig {
                        it.copy(autoPauseInLandscape = checked)
                    }
                },
            )

            HorizontalDivider()

            Text(
                text = stringResource(R.string.spike_exclusion_section),
                style = MaterialTheme.typography.labelLarge,
            )
            val externalTarget = diagnostics.lastExternalForegroundPackage
            Button(
                onClick = {
                    if (externalTarget != null) {
                        onToggleLeftOnlyExclusion(externalTarget)
                    }
                },
                enabled = externalTarget != null,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(
                    text = if (externalTarget != null) {
                        stringResource(R.string.spike_toggle_left_only_external, externalTarget)
                    } else {
                        stringResource(R.string.spike_toggle_left_only_external_none)
                    },
                )
            }

            OutlinedButton(
                onClick = { onToggleLeftOnlyExclusion(ownPackageName) },
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(text = stringResource(R.string.spike_toggle_left_only_switchr))
            }

            OutlinedButton(
                onClick = onResetAllTriggerConfig,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(text = stringResource(R.string.spike_reset_config))
            }
        }
    }
}

@Composable
private fun SwitchRow(
    label: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.bodyMedium,
            modifier = Modifier
                .weight(1f)
                .padding(end = 12.dp),
        )
        Switch(
            checked = checked,
            onCheckedChange = onCheckedChange,
        )
    }
}

@Composable
private fun SelectableOptionButton(
    label: String,
    selected: Boolean,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    val padding = PaddingValues(horizontal = 8.dp, vertical = 6.dp)
    if (selected) {
        FilledTonalButton(
            onClick = onClick,
            modifier = modifier,
            contentPadding = padding,
        ) {
            Text(text = label, style = MaterialTheme.typography.labelSmall)
        }
    } else {
        OutlinedButton(
            onClick = onClick,
            modifier = modifier,
            contentPadding = padding,
        ) {
            Text(text = label, style = MaterialTheme.typography.labelSmall)
        }
    }
}

private fun toggleLeftOnlyExclusion(targetPackage: String) {
    SwitchrAccessibilityService.updateTriggerConfig { current ->
        val nextExclusions = current.appExclusions.toMutableMap()
        if (current.exclusionForPackage(targetPackage) == EdgeExclusionMode.LEFT_ONLY) {
            nextExclusions.remove(targetPackage)
        } else {
            nextExclusions[targetPackage] = EdgeExclusionMode.LEFT_ONLY
        }
        current.copy(appExclusions = nextExclusions)
    }
}

@Composable
private fun SwitcherCalibrationCard(
    config: SwitcherConfig,
    telemetry: SwitcherTelemetryState,
    onUpdateConfig: ((SwitcherConfig) -> SwitcherConfig) -> Unit,
    onResetConfig: () -> Unit,
    onResetTelemetry: () -> Unit,
) {
    val yesLabel = stringResource(R.string.mru_bool_yes)
    val noLabel = stringResource(R.string.mru_bool_no)
    val noneLabel = stringResource(R.string.spike_value_none)

    Card(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text(
                text = stringResource(R.string.switcher_card_title),
                style = MaterialTheme.typography.titleMedium,
            )
            Text(
                text = stringResource(
                    R.string.switcher_status_summary,
                    if (telemetry.isHydrated) yesLabel else noLabel,
                    telemetry.activePhase.name,
                    telemetry.activeMode.name,
                    if (telemetry.isSlidebarLatched) yesLabel else noLabel,
                ),
                style = MaterialTheme.typography.bodySmall,
            )
            if (telemetry.isPersistenceDegraded) {
                Text(
                    text = stringResource(R.string.switcher_persistence_degraded),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )
            }

            HorizontalDivider()

            Text(
                text = stringResource(R.string.switcher_preset_section),
                style = MaterialTheme.typography.labelLarge,
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                listOf(
                    SlideVisualPreset.MATERIAL_YOU_TONAL to R.string.switcher_preset_tonal,
                    SlideVisualPreset.FROSTED_GLASS to R.string.switcher_preset_frosted,
                    SlideVisualPreset.PURE_ICON to R.string.switcher_preset_pure,
                ).forEach { (preset, labelRes) ->
                    SelectableOptionButton(
                        label = stringResource(labelRes),
                        selected = config.slidePreset == preset,
                        modifier = Modifier.weight(1f),
                        onClick = { onUpdateConfig { it.copy(slidePreset = preset) } },
                    )
                }
            }

            HorizontalDivider()

            Text(
                text = stringResource(R.string.switcher_swipe_down_section),
                style = MaterialTheme.typography.labelLarge,
            )
            VerticalActionSelectorGrid(
                selected = config.swipeDownAction,
                onSelect = { action -> onUpdateConfig { it.copy(swipeDownAction = action) } },
            )

            Text(
                text = stringResource(R.string.switcher_swipe_up_section),
                style = MaterialTheme.typography.labelLarge,
            )
            VerticalActionSelectorGrid(
                selected = config.swipeUpAction,
                onSelect = { action -> onUpdateConfig { it.copy(swipeUpAction = action) } },
            )

            Text(
                text = stringResource(R.string.switcher_opposite_edge_fixed_note),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            HorizontalDivider()

            SwitchRow(
                label = stringResource(R.string.switcher_toggle_live_switching),
                checked = config.liveSwitchingEnabled,
                onCheckedChange = { checked ->
                    onUpdateConfig { it.copy(liveSwitchingEnabled = checked) }
                },
            )
            SwitchRow(
                label = stringResource(R.string.switcher_toggle_bottom_up),
                checked = config.bottomUpOrder,
                onCheckedChange = { checked ->
                    onUpdateConfig { it.copy(bottomUpOrder = checked) }
                },
            )
            SwitchRow(
                label = stringResource(R.string.switcher_toggle_quick_flip),
                checked = config.quickFlipEnabled,
                onCheckedChange = { checked ->
                    onUpdateConfig { it.copy(quickFlipEnabled = checked) }
                },
            )

            HorizontalDivider()

            Text(
                text = stringResource(
                    R.string.switcher_telemetry_counters,
                    telemetry.quickFlipCommits,
                    telemetry.slideCommits,
                    telemetry.slidebarCommits,
                    telemetry.closeAttempts,
                    telemetry.liveSwitchesExecuted,
                    telemetry.liveRollbacksExecuted,
                    telemetry.delegatedBackCommits,
                    telemetry.delegatedBackCancels,
                ),
                style = MaterialTheme.typography.bodySmall,
            )
            Text(
                text = stringResource(
                    R.string.switcher_telemetry_last_action,
                    telemetry.lastActionSummary ?: noneLabel,
                ),
                style = MaterialTheme.typography.bodySmall,
            )

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                OutlinedButton(
                    onClick = onResetConfig,
                    modifier = Modifier.weight(1f),
                    contentPadding = PaddingValues(horizontal = 6.dp, vertical = 6.dp),
                ) {
                    Text(
                        text = stringResource(R.string.switcher_reset_config),
                        style = MaterialTheme.typography.labelSmall,
                    )
                }
                OutlinedButton(
                    onClick = onResetTelemetry,
                    modifier = Modifier.weight(1f),
                    contentPadding = PaddingValues(horizontal = 6.dp, vertical = 6.dp),
                ) {
                    Text(
                        text = stringResource(R.string.switcher_reset_telemetry),
                        style = MaterialTheme.typography.labelSmall,
                    )
                }
            }
        }
    }
}

@Composable
private fun VerticalActionSelectorGrid(
    selected: SlideVerticalAction,
    onSelect: (SlideVerticalAction) -> Unit,
) {
    val firstRow = listOf(
        SlideVerticalAction.NONE to R.string.switcher_action_none,
        SlideVerticalAction.CANCEL to R.string.switcher_action_cancel,
        SlideVerticalAction.HOME to R.string.switcher_action_home,
        SlideVerticalAction.BACK to R.string.switcher_action_back,
    )
    val secondRow = listOf(
        SlideVerticalAction.RECENTS to R.string.switcher_action_recents,
        SlideVerticalAction.OPEN_SLIDEBAR to R.string.switcher_action_slidebar,
        SlideVerticalAction.LOCK_SCREEN to R.string.switcher_action_lock,
    )
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        listOf(firstRow, secondRow).forEach { rowItems ->
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                rowItems.forEach { (action, labelRes) ->
                    SelectableOptionButton(
                        label = stringResource(labelRes),
                        selected = selected == action,
                        modifier = Modifier.weight(1f),
                        onClick = { onSelect(action) },
                    )
                }
            }
        }
    }
}
