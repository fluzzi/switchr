package com.switchr.app.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.graphics.Bitmap
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Badge
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.switchr.app.R
import com.switchr.app.iconpack.AppIconOverride
import com.switchr.app.iconpack.CachedAppIcon
import com.switchr.app.iconpack.ComponentInfoParser
import com.switchr.app.iconpack.CustomCornerFamily
import com.switchr.app.iconpack.CustomIconShapeSpec
import com.switchr.app.iconpack.CustomShapeBaseMode
import com.switchr.app.iconpack.IconPackRepository
import com.switchr.app.iconpack.IconPackRuntimeSnapshot
import com.switchr.app.iconpack.IconShapeGeometryGenerator
import com.switchr.app.iconpack.IconShapePreset
import com.switchr.app.iconpack.IconShapeSpec
import com.switchr.app.iconpack.LegacyIconReshapeMode
import com.switchr.app.iconpack.NormalizedComponent
import com.switchr.app.iconpack.NormalizedPathCommand
import com.switchr.app.mru.LaunchableAppInfo
import com.switchr.app.mru.MruRuntimeSnapshot
import com.switchr.app.mru.SystemGlobalAction
import com.switchr.app.privileged.ShizukuDiagnosticsSnapshot
import com.switchr.app.privileged.ShizukuPermissionStatus
import com.switchr.app.privileged.WriteSecureSettingsGrantResult
import com.switchr.app.render.SwitcherTelemetryState
import com.switchr.app.service.DebugTraceSnapshot
import com.switchr.app.trigger.EdgeTriggerConfig
import com.switchr.app.trigger.EdgeTriggerDiagnosticsState
import java.util.Locale
import kotlin.math.roundToInt
import kotlinx.coroutines.delay

private data class OverridePickerTarget(
    val app: LaunchableAppInfo,
    val component: NormalizedComponent,
)

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun IconPacksAndDiagnosticsScreen(
    iconPackState: IconPackRuntimeSnapshot,
    iconPackRepository: IconPackRepository<Bitmap>,
    mruSnapshot: MruRuntimeSnapshot,
    triggerConfig: EdgeTriggerConfig,
    triggerDiagnostics: EdgeTriggerDiagnosticsState,
    switcherTelemetry: SwitcherTelemetryState,
    serviceConnected: Boolean,
    shizukuDiagnostics: ShizukuDiagnosticsSnapshot = ShizukuDiagnosticsSnapshot(),
    onSetShizukuEnabled: (Boolean) -> Unit = {},
    onRequestShizukuPermission: () -> Unit = {},
    onResetShizukuCircuitBreaker: () -> Unit = {},
    onRefreshShizukuDiagnostics: () -> Unit = {},
    onSelectIconPack: (String?) -> Unit,
    onRescanPacks: () -> Unit,
    onSetMonochromeFallback: (Boolean) -> Unit,
    onSetCustomOverride: (NormalizedComponent, String, String) -> Unit,
    onForceSystemOverride: (NormalizedComponent) -> Unit,
    onClearOverride: (NormalizedComponent) -> Unit,
    onClearAllOverrides: () -> Unit,
    onEvictRamCache: () -> Unit,
    onClearAllCaches: () -> Unit,
    onToggleDiagnosticOverlay: (Boolean) -> Unit,
    onResetSwipeTelemetry: () -> Unit,
    onResetSwitcherTelemetry: () -> Unit,
    onRerunBootstrap: () -> Unit,
    onQuickSwitch: () -> Unit,
    onDispatchGlobalAction: (SystemGlobalAction) -> Unit,
    debugTracingEnabled: Boolean = false,
    debugTraceSnapshot: DebugTraceSnapshot = DebugTraceSnapshot(),
    onSetDebugTracingEnabled: (Boolean) -> Unit = {},
    onClearDebugTrace: () -> Unit = {},
    onSetIconShape: (IconShapeSpec) -> Unit = {},
    onSetLegacyReshapeMode: (LegacyIconReshapeMode) -> Unit = {},
    appVersion: AppVersionDisplay = AppVersionDisplay.FALLBACK,
    onOpenGitHubReleases: () -> Boolean = { false },
    onCopyObtainiumUrl: () -> Boolean = { false },
    onGrantWriteSecureSettings: suspend () -> WriteSecureSettingsGrantResult = {
        WriteSecureSettingsGrantResult.ShizukuNotReady
    },
    onCopyWriteSecureSettingsAdbCommand: () -> Boolean = { false },
    modifier: Modifier = Modifier,
) {
    var searchQuery by remember { mutableStateOf("") }
    var onlyOverrides by remember { mutableStateOf(false) }
    var pickerTarget by remember { mutableStateOf<OverridePickerTarget?>(null) }
    var showMoreShapesDialog by remember { mutableStateOf(false) }
    var showCustomShapeDialog by remember { mutableStateOf(false) }
    var diagnosticsExpanded by remember { mutableStateOf(false) }
    var lastPeekStatus by remember { mutableStateOf<Pair<Int, Int>?>(null) }
    var localCacheNonce by remember { mutableIntStateOf(0) }
    var updateFeedback by remember { mutableStateOf<UpdateActionFeedback?>(null) }
    var feedbackEpoch by remember { mutableIntStateOf(0) }

    LaunchedEffect(feedbackEpoch, updateFeedback) {
        val activeFeedback = updateFeedback
        if (activeFeedback != null && !activeFeedback.isError) {
            delay(3_500L)
            updateFeedback = null
        }
    }

    val yesLabel = stringResource(R.string.diag_bool_yes)
    val noLabel = stringResource(R.string.diag_bool_no)
    val noneLabel = stringResource(R.string.diag_none)
    val systemDefaultLabel = stringResource(R.string.icons_system_default)

    val activePackLabel = iconPackState.activePackInfo?.let { "${it.label} (${it.packageName})" }
        ?: iconPackState.activePackPackageName
        ?: systemDefaultLabel

    val filteredApps = remember(
        mruSnapshot.launchableApps,
        searchQuery,
        onlyOverrides,
        iconPackState.overrides,
    ) {
        val base = AppsCatalogFilter.filterLaunchableApps(mruSnapshot.launchableApps, searchQuery)
        if (!onlyOverrides) {
            base
        } else {
            val overriddenPackages = iconPackState.overrides.keys.map { it.packageName }.toSet()
            base.filter { it.packageName in overriddenPackages }
        }
    }

    LazyColumn(
        modifier = modifier.fillMaxSize(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        // 1. Icon Pack selector + Monochrome Fallback
        item {
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Text(
                        text = stringResource(R.string.icons_packs_section),
                        style = MaterialTheme.typography.titleMedium,
                    )
                    Text(
                        text = stringResource(
                            R.string.icons_active_summary,
                            activePackLabel,
                            iconPackState.installedPacks.size,
                        ),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )

                    PackRadioRow(
                        label = systemDefaultLabel,
                        sublabel = null,
                        selected = iconPackState.activePackPackageName == null,
                        onClick = { onSelectIconPack(null) },
                    )
                    iconPackState.installedPacks.forEach { pack ->
                        PackRadioRow(
                            label = pack.label,
                            sublabel = pack.packageName,
                            selected = iconPackState.activePackPackageName == pack.packageName,
                            onClick = { onSelectIconPack(pack.packageName) },
                        )
                    }

                    OutlinedButton(
                        onClick = onRescanPacks,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(stringResource(R.string.icons_btn_rescan))
                    }

                    HorizontalDivider()

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = stringResource(R.string.icons_monochrome_toggle),
                            style = MaterialTheme.typography.bodyMedium,
                            modifier = Modifier
                                .weight(1f)
                                .padding(end = 12.dp),
                        )
                        Switch(
                            checked = iconPackState.themedMonochromeFallback,
                            onCheckedChange = onSetMonochromeFallback,
                        )
                    }
                }
            }
        }

        // 1B. 2F Adaptive Icon Shape & Legacy Reshape
        item {
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Text(
                        text = stringResource(R.string.icons_shape_section),
                        style = MaterialTheme.typography.titleMedium,
                    )

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        IconShapeVectorPreview(
                            spec = iconPackState.iconShape,
                            fillColor = MaterialTheme.colorScheme.primaryContainer,
                            strokeColor = MaterialTheme.colorScheme.onPrimaryContainer,
                            modifier = Modifier.size(48.dp),
                        )
                        Text(
                            text = stringResource(
                                R.string.icons_shape_active_summary,
                                iconShapeDisplayName(iconPackState.iconShape),
                            ),
                            style = MaterialTheme.typography.bodyMedium,
                            modifier = Modifier.weight(1f),
                        )
                    }

                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        IconShapePreset.PRIMARY_PRESETS.forEach { preset ->
                            val spec = IconShapeSpec(
                                preset = preset,
                                custom = iconPackState.iconShape.custom,
                            )
                            FilterChip(
                                selected = iconPackState.iconShape.preset == preset,
                                onClick = { onSetIconShape(spec) },
                                leadingIcon = {
                                    IconShapeVectorPreview(
                                        spec = IconShapeSpec(preset = preset),
                                        fillColor = MaterialTheme.colorScheme.secondaryContainer,
                                        strokeColor = MaterialTheme.colorScheme.onSecondaryContainer,
                                        modifier = Modifier.size(18.dp),
                                    )
                                },
                                label = { Text(iconShapePresetLabel(preset)) },
                            )
                        }
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        OutlinedButton(
                            onClick = { showMoreShapesDialog = true },
                            modifier = Modifier.weight(1f),
                        ) {
                            Text(
                                text = stringResource(R.string.icons_shape_more_btn),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        OutlinedButton(
                            onClick = { showCustomShapeDialog = true },
                            modifier = Modifier.weight(1f),
                        ) {
                            Text(
                                text = stringResource(R.string.icons_shape_custom_btn),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }

                    HorizontalDivider()

                    Text(
                        text = stringResource(R.string.icons_legacy_reshape_title),
                        style = MaterialTheme.typography.titleSmall,
                    )
                    SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
                        val modes = LegacyIconReshapeMode.entries
                        modes.forEachIndexed { idx, mode ->
                            SegmentedButton(
                                selected = iconPackState.legacyReshapeMode == mode,
                                onClick = { onSetLegacyReshapeMode(mode) },
                                shape = SegmentedButtonDefaults.itemShape(index = idx, count = modes.size),
                            ) {
                                Text(
                                    text = legacyReshapeModeLabel(mode),
                                    maxLines = 1,
                                    softWrap = false,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                    }
                }
            }
        }

        // 2. 2D Individual Overrides Header
        item {
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Text(
                        text = stringResource(R.string.icons_overrides_section),
                        style = MaterialTheme.typography.titleMedium,
                    )
                    OutlinedTextField(
                        value = searchQuery,
                        onValueChange = { searchQuery = it },
                        label = { Text(stringResource(R.string.icons_overrides_search)) },
                        leadingIcon = {
                            Icon(imageVector = SwitchrIcons.Search, contentDescription = null)
                        },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        FilterChip(
                            selected = onlyOverrides,
                            onClick = { onlyOverrides = !onlyOverrides },
                            label = { Text(stringResource(R.string.icons_overrides_only_chip)) },
                        )
                        if (iconPackState.overrides.isNotEmpty()) {
                            TextButton(onClick = onClearAllOverrides) {
                                Text(stringResource(R.string.icons_overrides_clear_all))
                            }
                        }
                    }
                }
            }
        }

        if (filteredApps.isEmpty()) {
            item {
                Card(modifier = Modifier.fillMaxWidth()) {
                    Text(
                        text = stringResource(R.string.icons_overrides_empty),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(16.dp),
                    )
                }
            }
        } else {
            items(filteredApps, key = { it.profileKey.toStorageKey() }) { app ->
                val resolvedComponent = remember(app, iconPackState.overrides) {
                    resolveComponentForApp(app, iconPackState.overrides)
                }
                val existingOverrideEntry = remember(app, resolvedComponent, iconPackState.overrides) {
                    resolvedComponent?.let { comp ->
                        iconPackState.overrides[comp]?.let { comp to it }
                    } ?: iconPackState.overrides.entries
                        .firstOrNull { it.key.packageName == app.packageName }
                        ?.let { it.key to it.value }
                }

                OverrideAppRowCard(
                    app = app,
                    component = resolvedComponent,
                    existingOverrideKey = existingOverrideEntry?.first,
                    existingOverride = existingOverrideEntry?.second,
                    iconPackState = iconPackState,
                    iconPackRepository = iconPackRepository,
                    cacheNonce = localCacheNonce,
                    noneLabel = noneLabel,
                    onPickIcon = { comp ->
                        pickerTarget = OverridePickerTarget(app = app, component = comp)
                    },
                    onForceSystem = onForceSystemOverride,
                    onClear = onClearOverride,
                )
            }
        }

        // 2B. Shizuku Optional Mode (4A-4C + Circuit Breaker)
        item {
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Text(
                        text = stringResource(R.string.shizuku_section_title),
                        style = MaterialTheme.typography.titleMedium,
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = stringResource(R.string.shizuku_toggle_opt_in),
                            style = MaterialTheme.typography.bodyMedium,
                            modifier = Modifier.weight(1f),
                        )
                        Switch(
                            checked = shizukuDiagnostics.shizukuEnabled,
                            onCheckedChange = onSetShizukuEnabled,
                        )
                    }

                    Text(
                        text = stringResource(
                            R.string.shizuku_status_manager_label,
                            if (shizukuDiagnostics.isManagerInstalled) yesLabel else noLabel,
                            if (shizukuDiagnostics.isBinderAlive) yesLabel else noLabel,
                        ),
                        style = MaterialTheme.typography.bodySmall,
                    )

                    val permLabelRes = when (shizukuDiagnostics.permissionStatus) {
                        ShizukuPermissionStatus.NOT_INSTALLED -> R.string.shizuku_status_perm_not_installed
                        ShizukuPermissionStatus.BINDER_NOT_RUNNING -> R.string.shizuku_status_perm_binder_dead
                        ShizukuPermissionStatus.PERMISSION_REQUIRED -> R.string.shizuku_status_perm_required
                        ShizukuPermissionStatus.GRANTED -> R.string.shizuku_status_perm_granted
                    }
                    Text(
                        text = stringResource(permLabelRes),
                        style = MaterialTheme.typography.bodySmall,
                        color = if (shizukuDiagnostics.permissionStatus == ShizukuPermissionStatus.GRANTED) {
                            MaterialTheme.colorScheme.primary
                        } else {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        },
                    )

                    Text(
                        text = stringResource(
                            R.string.shizuku_status_backend,
                            shizukuDiagnostics.activeBackend.name,
                            shizukuDiagnostics.cachedRunningAppCount,
                            if (shizukuDiagnostics.removeTaskSupported) yesLabel else noLabel,
                        ),
                        style = MaterialTheme.typography.bodySmall,
                    )

                    Text(
                        text = if (shizukuDiagnostics.isCircuitBreakerOpen) {
                            stringResource(
                                R.string.shizuku_circuit_open,
                                shizukuDiagnostics.circuitTripCount,
                                shizukuDiagnostics.circuitTripReason ?: noneLabel,
                            )
                        } else {
                            stringResource(
                                R.string.shizuku_circuit_closed,
                                shizukuDiagnostics.circuitTripCount,
                            )
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = if (shizukuDiagnostics.isCircuitBreakerOpen) {
                            MaterialTheme.colorScheme.error
                        } else {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        },
                    )

                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        if (shizukuDiagnostics.shizukuEnabled &&
                            shizukuDiagnostics.isBinderAlive &&
                            shizukuDiagnostics.permissionStatus == ShizukuPermissionStatus.PERMISSION_REQUIRED
                        ) {
                            FilledTonalButton(onClick = onRequestShizukuPermission) {
                                Text(stringResource(R.string.shizuku_btn_request_permission))
                            }
                        }
                        if (shizukuDiagnostics.isCircuitBreakerOpen) {
                            OutlinedButton(onClick = onResetShizukuCircuitBreaker) {
                                Text(stringResource(R.string.shizuku_btn_reset_breaker))
                            }
                        }
                        OutlinedButton(onClick = onRefreshShizukuDiagnostics) {
                            Text(stringResource(R.string.shizuku_btn_refresh))
                        }
                    }

                    HorizontalDivider()

                    WriteSecureSettingsSection(
                        shizukuDiagnostics = shizukuDiagnostics,
                        onGrantWriteSecureSettings = onGrantWriteSecureSettings,
                        onCopyWriteSecureSettingsAdbCommand = onCopyWriteSecureSettingsAdbCommand,
                    )
                }
            }
        }

        // 3. Collapsible Pixel 9 Empirical Diagnostics & Cache Metrics
        item {
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { diagnosticsExpanded = !diagnosticsExpanded },
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = stringResource(R.string.diag_section_title),
                            style = MaterialTheme.typography.titleMedium,
                            modifier = Modifier.weight(1f),
                        )
                        Icon(
                            imageVector = if (diagnosticsExpanded) {
                                SwitchrIcons.ArrowUp
                            } else {
                                SwitchrIcons.ArrowDown
                            },
                            contentDescription = null,
                        )
                    }

                    AnimatedVisibility(visible = diagnosticsExpanded) {
                        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                            HorizontalDivider()

                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text(
                                    text = stringResource(R.string.trigger_preview_diag_overlay),
                                    style = MaterialTheme.typography.bodyMedium,
                                )
                                Switch(
                                    checked = triggerConfig.diagnosticOverlayVisible,
                                    onCheckedChange = onToggleDiagnosticOverlay,
                                )
                            }

                            Text(
                                text = stringResource(
                                    R.string.diag_appfilter_summary,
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
                                    R.string.diag_cache_summary,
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
                                stringResource(R.string.diag_peek_ok, hits, total)
                            } ?: stringResource(R.string.diag_peek_none)
                            Text(
                                text = stringResource(
                                    R.string.diag_ui_io_summary,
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
                                        localCacheNonce++
                                        lastPeekStatus = null
                                        onEvictRamCache()
                                    },
                                    modifier = Modifier.weight(1f),
                                ) {
                                    Text(
                                        text = stringResource(R.string.diag_btn_evict_ram),
                                        style = MaterialTheme.typography.labelSmall,
                                    )
                                }
                                OutlinedButton(
                                    onClick = {
                                        localCacheNonce++
                                        lastPeekStatus = null
                                        onClearAllCaches()
                                    },
                                    modifier = Modifier.weight(1f),
                                ) {
                                    Text(
                                        text = stringResource(R.string.diag_btn_clear_all),
                                        style = MaterialTheme.typography.labelSmall,
                                    )
                                }
                            }

                            FilledTonalButton(
                                onClick = {
                                    val targets = mruSnapshot.launchableApps.take(8)
                                    var ramHits = 0
                                    for (app in targets) {
                                        if (iconPackRepository.peekMemoryIcon(
                                                app.packageName,
                                                app.activityName,
                                                app.userId,
                                            ) != null
                                        ) {
                                            ramHits++
                                        }
                                    }
                                    lastPeekStatus = ramHits to targets.size
                                },
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Text(stringResource(R.string.diag_btn_verify_io))
                            }

                            HorizontalDivider()

                            Text(
                                text = stringResource(
                                    R.string.diag_triggers_summary,
                                    triggerDiagnostics.orientation.name,
                                    triggerDiagnostics.screenBounds.width,
                                    triggerDiagnostics.screenBounds.height,
                                    triggerDiagnostics.foregroundAppPackage ?: noneLabel,
                                    triggerDiagnostics.lastExternalForegroundPackage ?: noneLabel,
                                    triggerDiagnostics.activeExclusionMode.name,
                                    if (triggerDiagnostics.isImeVisible) yesLabel else noLabel,
                                    if (triggerDiagnostics.isFullscreen) yesLabel else noLabel,
                                ),
                                style = MaterialTheme.typography.bodySmall,
                            )
                            Text(
                                text = stringResource(
                                    R.string.diag_swipe_counters,
                                    triggerDiagnostics.totalCapturedSwipes,
                                    triggerDiagnostics.leftCapturedSwipes,
                                    triggerDiagnostics.rightCapturedSwipes,
                                    triggerDiagnostics.delegatedBackSwipes,
                                ),
                                style = MaterialTheme.typography.bodySmall,
                            )
                            Text(
                                text = stringResource(
                                    R.string.diag_switcher_counters,
                                    switcherTelemetry.activePhase.name,
                                    switcherTelemetry.activeMode.name,
                                    switcherTelemetry.quickFlipCommits,
                                    switcherTelemetry.slideCommits,
                                    switcherTelemetry.slidebarCommits,
                                    switcherTelemetry.closeAttempts,
                                    switcherTelemetry.liveSwitchesExecuted,
                                    switcherTelemetry.liveRollbacksExecuted,
                                ),
                                style = MaterialTheme.typography.bodySmall,
                            )
                            Text(
                                text = stringResource(
                                    R.string.diag_last_action,
                                    switcherTelemetry.lastActionSummary ?: noneLabel,
                                ),
                                style = MaterialTheme.typography.bodySmall,
                            )

                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                OutlinedButton(
                                    onClick = onResetSwipeTelemetry,
                                    modifier = Modifier.weight(1f),
                                ) {
                                    Text(
                                        text = stringResource(R.string.diag_btn_reset_swipes),
                                        style = MaterialTheme.typography.labelSmall,
                                    )
                                }
                                OutlinedButton(
                                    onClick = onResetSwitcherTelemetry,
                                    modifier = Modifier.weight(1f),
                                ) {
                                    Text(
                                        text = stringResource(R.string.diag_btn_reset_switcher_telemetry),
                                        style = MaterialTheme.typography.labelSmall,
                                    )
                                }
                            }

                            OutlinedButton(
                                onClick = onRerunBootstrap,
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Text(stringResource(R.string.diag_btn_rerun_bootstrap))
                            }

                            val quickTarget = mruSnapshot.quickSwitchTarget
                            FilledTonalButton(
                                onClick = onQuickSwitch,
                                enabled = serviceConnected && quickTarget != null,
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Text(
                                    text = if (quickTarget != null) {
                                        stringResource(R.string.diag_btn_quick_switch, quickTarget.label)
                                    } else {
                                        stringResource(R.string.diag_btn_quick_switch_none)
                                    },
                                )
                            }

                            Text(
                                text = stringResource(R.string.diag_global_actions_label),
                                style = MaterialTheme.typography.labelMedium,
                            )
                            FlowRow(
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalArrangement = Arrangement.spacedBy(4.dp),
                            ) {
                                val actions = listOf(
                                    SystemGlobalAction.HOME to stringResource(R.string.diag_action_home),
                                    SystemGlobalAction.BACK to stringResource(R.string.diag_action_back),
                                    SystemGlobalAction.RECENTS to stringResource(R.string.diag_action_recents),
                                    SystemGlobalAction.LOCK_SCREEN to stringResource(R.string.diag_action_lock),
                                )
                                actions.forEach { (action, label) ->
                                    OutlinedButton(
                                        onClick = { onDispatchGlobalAction(action) },
                                        enabled = serviceConnected,
                                    ) {
                                        Text(label)
                                    }
                                }
                            }

                            HorizontalDivider()

                            val traceContext = LocalContext.current
                            val traceScrollState = rememberScrollState()
                            val traceClipLabel = stringResource(R.string.diag_debug_trace_clip_label)
                            var copiedRecently by remember { mutableStateOf(false) }

                            LaunchedEffect(copiedRecently) {
                                if (copiedRecently) {
                                    delay(2_000L)
                                    copiedRecently = false
                                }
                            }
                            LaunchedEffect(debugTraceSnapshot.totalRecordedCount) {
                                if (debugTraceSnapshot.entries.isNotEmpty()) {
                                    traceScrollState.scrollTo(traceScrollState.maxValue)
                                }
                            }

                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Column(
                                    modifier = Modifier
                                        .weight(1f)
                                        .padding(end = 12.dp),
                                ) {
                                    Text(
                                        text = stringResource(R.string.diag_debug_trace_toggle),
                                        style = MaterialTheme.typography.bodyMedium,
                                    )
                                    Text(
                                        text = stringResource(R.string.diag_debug_trace_hint),
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                                Switch(
                                    checked = debugTracingEnabled,
                                    onCheckedChange = onSetDebugTracingEnabled,
                                )
                            }

                            Text(
                                text = stringResource(
                                    R.string.diag_debug_trace_counters,
                                    debugTraceSnapshot.entries.size,
                                    debugTraceSnapshot.totalRecordedCount,
                                    debugTraceSnapshot.droppedCount,
                                ),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )

                            Surface(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .heightIn(min = 96.dp, max = 220.dp),
                                shape = RoundedCornerShape(12.dp),
                                color = MaterialTheme.colorScheme.surfaceContainerLow,
                                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                            ) {
                                Box(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .verticalScroll(traceScrollState)
                                        .padding(10.dp),
                                ) {
                                    if (debugTraceSnapshot.entries.isEmpty()) {
                                        Text(
                                            text = stringResource(
                                                if (debugTracingEnabled) {
                                                    R.string.diag_debug_trace_empty_active
                                                } else {
                                                    R.string.diag_debug_trace_empty_disabled
                                                },
                                            ),
                                            style = MaterialTheme.typography.bodySmall.copy(
                                                fontFamily = FontFamily.Monospace,
                                            ),
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        )
                                    } else {
                                        val formattedTrace = remember(debugTraceSnapshot) {
                                            debugTraceSnapshot.entries.joinToString("\n") { it.formatLine() }
                                        }
                                        Text(
                                            text = formattedTrace,
                                            style = MaterialTheme.typography.labelSmall.copy(
                                                fontFamily = FontFamily.Monospace,
                                            ),
                                        )
                                    }
                                }
                            }

                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                FilledTonalButton(
                                    onClick = {
                                        val cm = traceContext.getSystemService(ClipboardManager::class.java)
                                        if (cm != null) {
                                            cm.setPrimaryClip(
                                                ClipData.newPlainText(
                                                    traceClipLabel,
                                                    debugTraceSnapshot.formatPlainText(),
                                                ),
                                            )
                                            copiedRecently = true
                                        }
                                    },
                                    enabled = debugTraceSnapshot.entries.isNotEmpty(),
                                    modifier = Modifier.weight(1f),
                                ) {
                                    Text(
                                        text = stringResource(
                                            if (copiedRecently) {
                                                R.string.diag_debug_trace_copied_feedback
                                            } else {
                                                R.string.diag_debug_trace_btn_copy
                                            },
                                        ),
                                        style = MaterialTheme.typography.labelSmall,
                                    )
                                }
                                OutlinedButton(
                                    onClick = {
                                        copiedRecently = false
                                        onClearDebugTrace()
                                    },
                                    enabled = debugTraceSnapshot.entries.isNotEmpty() ||
                                        debugTraceSnapshot.totalRecordedCount > 0L,
                                    modifier = Modifier.weight(1f),
                                ) {
                                    Text(
                                        text = stringResource(R.string.diag_debug_trace_btn_clear),
                                        style = MaterialTheme.typography.labelSmall,
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }

        // 4. Version & Offline Updates (Obtainium + External Browser)
        item {
            OfflineUpdatesCard(
                appVersion = appVersion,
                updateFeedback = updateFeedback,
                onCheckGitHub = {
                    val ok = onOpenGitHubReleases()
                    feedbackEpoch++
                    updateFeedback = if (ok) {
                        UpdateActionFeedback.OPENED_RELEASES_IN_BROWSER
                    } else {
                        UpdateActionFeedback.BROWSER_UNAVAILABLE
                    }
                },
                onCopyObtainium = {
                    val ok = onCopyObtainiumUrl()
                    feedbackEpoch++
                    updateFeedback = if (ok) {
                        UpdateActionFeedback.COPIED_OBTAINIUM_URL
                    } else {
                        UpdateActionFeedback.CLIPBOARD_UNAVAILABLE
                    }
                },
            )
        }
    }

    val activeTarget = pickerTarget
    val activePack = iconPackState.activePackPackageName
    if (activeTarget != null && activePack != null) {
        IconOverridePickerDialog(
            target = activeTarget,
            activePackPackageName = activePack,
            iconPackRepository = iconPackRepository,
            onSelectDrawable = { drawableName ->
                onSetCustomOverride(activeTarget.component, activePack, drawableName)
                pickerTarget = null
            },
            onDismiss = { pickerTarget = null },
        )
    }

    if (showMoreShapesDialog) {
        MoreIconShapesDialog(
            currentShape = iconPackState.iconShape,
            onDismiss = { showMoreShapesDialog = false },
            onSelectPreset = { preset ->
                onSetIconShape(
                    IconShapeSpec(
                        preset = preset,
                        custom = iconPackState.iconShape.custom,
                    ),
                )
                showMoreShapesDialog = false
            },
        )
    }

    if (showCustomShapeDialog) {
        val seededCustom = remember(iconPackState.iconShape) {
            CustomIconShapeSpec.fromShape(iconPackState.iconShape)
        }
        CustomIconShapeDialog(
            initialCustom = seededCustom,
            onDismiss = { showCustomShapeDialog = false },
            onApplyCustom = { customSpec ->
                onSetIconShape(
                    IconShapeSpec(
                        preset = IconShapePreset.CUSTOM,
                        custom = customSpec,
                    ),
                )
                showCustomShapeDialog = false
            },
        )
    }
}

@Composable
private fun OfflineUpdatesCard(
    appVersion: AppVersionDisplay,
    updateFeedback: UpdateActionFeedback?,
    onCheckGitHub: () -> Unit,
    onCopyObtainium: () -> Unit,
) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text(
                text = stringResource(R.string.updates_section_title),
                style = MaterialTheme.typography.titleMedium,
            )
            Text(
                text = stringResource(
                    R.string.updates_installed_version,
                    appVersion.formatVersionLabel(),
                ),
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = FontWeight.Medium,
            )
            Text(
                text = stringResource(R.string.updates_privacy_body),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Text(
                text = stringResource(
                    R.string.updates_repo_url_label,
                    AppUpdateLinks.GITHUB_REPO_URL,
                ),
                style = MaterialTheme.typography.labelSmall.copy(
                    fontFamily = FontFamily.Monospace,
                ),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                FilledTonalButton(
                    onClick = onCheckGitHub,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(text = stringResource(R.string.updates_btn_check_github))
                }
                OutlinedButton(
                    onClick = onCopyObtainium,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(
                        text = stringResource(
                            if (updateFeedback == UpdateActionFeedback.COPIED_OBTAINIUM_URL) {
                                R.string.updates_btn_copied_obtainium
                            } else {
                                R.string.updates_btn_copy_obtainium
                            },
                        ),
                    )
                }
            }
            if (updateFeedback != null) {
                val feedbackText = when (updateFeedback) {
                    UpdateActionFeedback.OPENED_RELEASES_IN_BROWSER ->
                        stringResource(R.string.updates_feedback_opened_browser)
                    UpdateActionFeedback.BROWSER_UNAVAILABLE ->
                        stringResource(R.string.updates_feedback_no_browser)
                    UpdateActionFeedback.COPIED_OBTAINIUM_URL ->
                        stringResource(R.string.updates_feedback_copied, AppUpdateLinks.GITHUB_REPO_URL)
                    UpdateActionFeedback.CLIPBOARD_UNAVAILABLE ->
                        stringResource(R.string.updates_feedback_clipboard_error)
                }
                Text(
                    text = feedbackText,
                    style = MaterialTheme.typography.bodySmall,
                    color = if (updateFeedback.isError) {
                        MaterialTheme.colorScheme.error
                    } else {
                        MaterialTheme.colorScheme.primary
                    },
                )
            }
        }
    }
}

@Composable
private fun IconShapeVectorPreview(
    spec: IconShapeSpec,
    fillColor: Color,
    strokeColor: Color,
    modifier: Modifier = Modifier,
) {
    val commands = remember(spec) {
        IconShapeGeometryGenerator.generateNormalizedCommands(spec)
    }
    Canvas(modifier = modifier) {
        val s = minOf(size.width, size.height)
        val dx = (size.width - s) * 0.5f
        val dy = (size.height - s) * 0.5f
        val path = Path().apply {
            for (cmd in commands) {
                when (cmd) {
                    is NormalizedPathCommand.MoveTo -> moveTo(dx + cmd.x * s, dy + cmd.y * s)
                    is NormalizedPathCommand.LineTo -> lineTo(dx + cmd.x * s, dy + cmd.y * s)
                    is NormalizedPathCommand.CubicTo -> cubicTo(
                        dx + cmd.x1 * s,
                        dy + cmd.y1 * s,
                        dx + cmd.x2 * s,
                        dy + cmd.y2 * s,
                        dx + cmd.x3 * s,
                        dy + cmd.y3 * s,
                    )
                    NormalizedPathCommand.Close -> close()
                }
            }
        }
        drawPath(path = path, color = fillColor)
        drawPath(path = path, color = strokeColor, style = Stroke(width = 1.5.dp.toPx()))
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun MoreIconShapesDialog(
    currentShape: IconShapeSpec,
    onDismiss: () -> Unit,
    onSelectPreset: (IconShapePreset) -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.icons_shape_more_title)) },
        text = {
            FlowRow(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                IconShapePreset.MORE_PRESETS.forEach { preset ->
                    FilterChip(
                        selected = currentShape.preset == preset,
                        onClick = { onSelectPreset(preset) },
                        leadingIcon = {
                            IconShapeVectorPreview(
                                spec = IconShapeSpec(preset = preset),
                                fillColor = MaterialTheme.colorScheme.secondaryContainer,
                                strokeColor = MaterialTheme.colorScheme.onSecondaryContainer,
                                modifier = Modifier.size(18.dp),
                            )
                        },
                        label = { Text(iconShapePresetLabel(preset)) },
                    )
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.icons_picker_close))
            }
        },
    )
}

@Composable
private fun CustomIconShapeDialog(
    initialCustom: CustomIconShapeSpec,
    onDismiss: () -> Unit,
    onApplyCustom: (CustomIconShapeSpec) -> Unit,
) {
    var draft by remember(initialCustom) { mutableStateOf(initialCustom) }
    val previewSpec = remember(draft) {
        IconShapeSpec(preset = IconShapePreset.CUSTOM, custom = draft)
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.icons_shape_custom_title)) },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Box(
                    modifier = Modifier.fillMaxWidth(),
                    contentAlignment = Alignment.Center,
                ) {
                    IconShapeVectorPreview(
                        spec = previewSpec,
                        fillColor = MaterialTheme.colorScheme.primaryContainer,
                        strokeColor = MaterialTheme.colorScheme.onPrimaryContainer,
                        modifier = Modifier.size(84.dp),
                    )
                }

                BaseModeSelectorRow(
                    selected = draft.baseMode,
                    onSelect = { mode -> draft = draft.copy(baseMode = mode) },
                )

                if (draft.baseMode == CustomShapeBaseMode.ORGANIC_PEBBLE) {
                    CornerSizeSlider(
                        label = stringResource(
                            R.string.icons_shape_pebble_squash,
                            (draft.organicSquash * 100f).roundToInt(),
                        ),
                        value = draft.organicSquash,
                        onValueChange = { next -> draft = draft.copy(organicSquash = next) },
                    )
                    CornerSizeSlider(
                        label = stringResource(
                            R.string.icons_shape_pebble_asymmetry,
                            (draft.organicAsymmetry * 100f).roundToInt(),
                        ),
                        value = draft.organicAsymmetry,
                        onValueChange = { next -> draft = draft.copy(organicAsymmetry = next) },
                    )
                    CornerSizeSlider(
                        label = stringResource(
                            R.string.icons_shape_pebble_rotation,
                            (draft.organicRotation * 360f).roundToInt(),
                        ),
                        value = draft.organicRotation,
                        onValueChange = { next -> draft = draft.copy(organicRotation = next) },
                    )
                } else {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = stringResource(R.string.icons_shape_corners_linked),
                            style = MaterialTheme.typography.bodyMedium,
                            modifier = Modifier.weight(1f),
                        )
                        Switch(
                            checked = draft.cornersLinked,
                            onCheckedChange = { linked ->
                                draft = if (!linked && draft.cornersLinked) {
                                    val g = draft.globalCornerSize
                                    draft.copy(
                                        cornersLinked = false,
                                        topLeft = g,
                                        topRight = g,
                                        bottomRight = g,
                                        bottomLeft = g,
                                        topLeftFamily = draft.topLeftFamily ?: draft.cornerFamily,
                                        topRightFamily = draft.topRightFamily ?: draft.cornerFamily,
                                        bottomRightFamily = draft.bottomRightFamily ?: draft.cornerFamily,
                                        bottomLeftFamily = draft.bottomLeftFamily ?: draft.cornerFamily,
                                    )
                                } else {
                                    draft.copy(cornersLinked = linked)
                                }
                            },
                        )
                    }

                    if (draft.cornersLinked) {
                        Text(
                            text = stringResource(R.string.icons_shape_corner_family),
                            style = MaterialTheme.typography.titleSmall,
                        )
                        CornerFamilySelectorRow(
                            selected = draft.cornerFamily,
                            onSelect = { family -> draft = draft.copy(cornerFamily = family) },
                        )
                        CornerSizeSlider(
                            label = stringResource(
                                R.string.icons_shape_corner_all,
                                (draft.globalCornerSize * 100f).roundToInt(),
                            ),
                            value = draft.globalCornerSize,
                            enabled = draft.cornerFamily != CustomCornerFamily.SQUARE,
                            onValueChange = { next ->
                                draft = draft.copy(
                                    globalCornerSize = next,
                                    topLeft = next,
                                    topRight = next,
                                    bottomRight = next,
                                    bottomLeft = next,
                                )
                            },
                        )
                    } else {
                        CornerShapeControlBlock(
                            title = stringResource(R.string.icons_shape_corner_tl_title),
                            sliderLabel = stringResource(
                                R.string.icons_shape_corner_tl,
                                (draft.topLeft * 100f).roundToInt(),
                            ),
                            family = draft.effectiveTopLeftFamily,
                            cornerSize = draft.topLeft,
                            onFamilyChange = { family -> draft = draft.copy(topLeftFamily = family) },
                            onSizeChange = { next -> draft = draft.copy(topLeft = next) },
                        )
                        CornerShapeControlBlock(
                            title = stringResource(R.string.icons_shape_corner_tr_title),
                            sliderLabel = stringResource(
                                R.string.icons_shape_corner_tr,
                                (draft.topRight * 100f).roundToInt(),
                            ),
                            family = draft.effectiveTopRightFamily,
                            cornerSize = draft.topRight,
                            onFamilyChange = { family -> draft = draft.copy(topRightFamily = family) },
                            onSizeChange = { next -> draft = draft.copy(topRight = next) },
                        )
                        CornerShapeControlBlock(
                            title = stringResource(R.string.icons_shape_corner_br_title),
                            sliderLabel = stringResource(
                                R.string.icons_shape_corner_br,
                                (draft.bottomRight * 100f).roundToInt(),
                            ),
                            family = draft.effectiveBottomRightFamily,
                            cornerSize = draft.bottomRight,
                            onFamilyChange = { family -> draft = draft.copy(bottomRightFamily = family) },
                            onSizeChange = { next -> draft = draft.copy(bottomRight = next) },
                        )
                        CornerShapeControlBlock(
                            title = stringResource(R.string.icons_shape_corner_bl_title),
                            sliderLabel = stringResource(
                                R.string.icons_shape_corner_bl,
                                (draft.bottomLeft * 100f).roundToInt(),
                            ),
                            family = draft.effectiveBottomLeftFamily,
                            cornerSize = draft.bottomLeft,
                            onFamilyChange = { family -> draft = draft.copy(bottomLeftFamily = family) },
                            onSizeChange = { next -> draft = draft.copy(bottomLeft = next) },
                        )
                    }

                    CornerSizeSlider(
                        label = stringResource(
                            R.string.icons_shape_curve_tension,
                            (draft.curveTension * 100f).roundToInt(),
                        ),
                        value = draft.curveTension,
                        enabled = draft.hasAnyRoundedCorner,
                        onValueChange = { next -> draft = draft.copy(curveTension = next) },
                    )
                }
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.apps_pairs_cancel))
            }
        },
        confirmButton = {
            Button(onClick = { onApplyCustom(draft) }) {
                Text(stringResource(R.string.icons_shape_apply))
            }
        },
    )
}

@Composable
private fun BaseModeSelectorRow(
    selected: CustomShapeBaseMode,
    onSelect: (CustomShapeBaseMode) -> Unit,
) {
    val modes = CustomShapeBaseMode.entries
    SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
        modes.forEachIndexed { idx, mode ->
            SegmentedButton(
                selected = selected == mode,
                onClick = { onSelect(mode) },
                shape = SegmentedButtonDefaults.itemShape(index = idx, count = modes.size),
            ) {
                Text(
                    text = stringResource(
                        when (mode) {
                            CustomShapeBaseMode.CORNERS -> R.string.icons_shape_base_mode_corners
                            CustomShapeBaseMode.ORGANIC_PEBBLE -> R.string.icons_shape_base_mode_pebble
                        },
                    ),
                    maxLines = 1,
                )
            }
        }
    }
}

@Composable
private fun CornerFamilySelectorRow(
    selected: CustomCornerFamily,
    onSelect: (CustomCornerFamily) -> Unit,
) {
    val families = CustomCornerFamily.entries
    SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
        families.forEachIndexed { idx, family ->
            SegmentedButton(
                selected = selected == family,
                onClick = { onSelect(family) },
                shape = SegmentedButtonDefaults.itemShape(index = idx, count = families.size),
            ) {
                Text(
                    text = stringResource(
                        when (family) {
                            CustomCornerFamily.SQUARE -> R.string.icons_shape_family_square
                            CustomCornerFamily.ROUNDED -> R.string.icons_shape_family_rounded
                            CustomCornerFamily.CUT -> R.string.icons_shape_family_cut
                        },
                    ),
                    maxLines = 1,
                )
            }
        }
    }
}

@Composable
private fun CornerShapeControlBlock(
    title: String,
    sliderLabel: String,
    family: CustomCornerFamily,
    cornerSize: Float,
    onFamilyChange: (CustomCornerFamily) -> Unit,
    onSizeChange: (Float) -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(
            text = title,
            style = MaterialTheme.typography.titleSmall,
        )
        CornerFamilySelectorRow(
            selected = family,
            onSelect = onFamilyChange,
        )
        CornerSizeSlider(
            label = sliderLabel,
            value = cornerSize,
            enabled = family != CustomCornerFamily.SQUARE,
            onValueChange = onSizeChange,
        )
    }
}

@Composable
private fun CornerSizeSlider(
    label: String,
    value: Float,
    enabled: Boolean = true,
    onValueChange: (Float) -> Unit,
) {
    Column {
        Text(
            text = label,
            style = MaterialTheme.typography.bodySmall,
            color = if (enabled) {
                MaterialTheme.colorScheme.onSurface
            } else {
                MaterialTheme.colorScheme.onSurface.copy(alpha = 0.45f)
            },
        )
        Slider(
            value = value,
            enabled = enabled,
            onValueChange = { raw ->
                if (raw.isFinite()) {
                    onValueChange(raw.coerceIn(0f, 1f))
                }
            },
            valueRange = 0f..1f,
        )
    }
}

@Composable
private fun iconShapeDisplayName(spec: IconShapeSpec): String = iconShapePresetLabel(spec.preset)

@Composable
private fun iconShapePresetLabel(preset: IconShapePreset): String = when (preset) {
    IconShapePreset.ROUND -> stringResource(R.string.icons_shape_round)
    IconShapePreset.SQUIRCLE -> stringResource(R.string.icons_shape_squircle)
    IconShapePreset.ROUNDED_SQUARE -> stringResource(R.string.icons_shape_rounded_square)
    IconShapePreset.FLOWER -> stringResource(R.string.icons_shape_flower)
    IconShapePreset.SQUARE -> stringResource(R.string.icons_shape_square)
    IconShapePreset.TEARDROP -> stringResource(R.string.icons_shape_teardrop)
    IconShapePreset.PEBBLE -> stringResource(R.string.icons_shape_pebble)
    IconShapePreset.VESSEL -> stringResource(R.string.icons_shape_vessel)
    IconShapePreset.PENTAGON -> stringResource(R.string.icons_shape_pentagon)
    IconShapePreset.HEXAGON_FLAT -> stringResource(R.string.icons_shape_hexagon_flat)
    IconShapePreset.HEXAGON_POINTY -> stringResource(R.string.icons_shape_hexagon_pointy)
    IconShapePreset.HEPTAGON -> stringResource(R.string.icons_shape_heptagon)
    IconShapePreset.OCTAGON -> stringResource(R.string.icons_shape_octagon)
    IconShapePreset.CROP -> stringResource(R.string.icons_shape_crop)
    IconShapePreset.CUSTOM -> stringResource(R.string.icons_shape_custom)
}

@Composable
private fun legacyReshapeModeLabel(mode: LegacyIconReshapeMode): String = when (mode) {
    LegacyIconReshapeMode.OFF -> stringResource(R.string.icons_legacy_reshape_off)
    LegacyIconReshapeMode.AUTO -> stringResource(R.string.icons_legacy_reshape_auto)
    LegacyIconReshapeMode.ALWAYS -> stringResource(R.string.icons_legacy_reshape_always)
}

@Composable
private fun PackRadioRow(
    label: String,
    sublabel: String?,
    selected: Boolean,
    onClick: () -> Unit,
) {
    Surface(
        onClick = onClick,
        shape = RoundedCornerShape(12.dp),
        color = if (selected) {
            MaterialTheme.colorScheme.secondaryContainer
        } else {
            MaterialTheme.colorScheme.surfaceContainerLow
        },
        modifier = Modifier.fillMaxWidth(),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 10.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            RadioButton(selected = selected, onClick = onClick)
            Spacer(modifier = Modifier.width(6.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = label,
                    style = MaterialTheme.typography.bodyMedium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (sublabel != null) {
                    Text(
                        text = sublabel,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
    }
}

@Composable
private fun OverrideAppRowCard(
    app: LaunchableAppInfo,
    component: NormalizedComponent?,
    existingOverrideKey: NormalizedComponent?,
    existingOverride: AppIconOverride?,
    iconPackState: IconPackRuntimeSnapshot,
    iconPackRepository: IconPackRepository<Bitmap>,
    cacheNonce: Int,
    noneLabel: String,
    onPickIcon: (NormalizedComponent) -> Unit,
    onForceSystem: (NormalizedComponent) -> Unit,
    onClear: (NormalizedComponent) -> Unit,
) {
    val cachedInitial = remember(
        app.packageName,
        app.activityName,
        app.userId,
        iconPackState.generation,
        cacheNonce,
    ) {
        iconPackRepository.peekMemoryIcon(app.packageName, app.activityName, app.userId)
    }
    val resolvedIcon by produceState<CachedAppIcon<Bitmap>?>(
        initialValue = cachedInitial,
        app.packageName,
        app.activityName,
        app.userId,
        iconPackState.generation,
        cacheNonce,
    ) {
        value = cachedInitial ?: iconPackRepository.resolveAppIcon(
            app.packageName,
            app.activityName,
            app.userId,
        )
    }

    val accentArgb = resolvedIcon?.accentColorArgb
        ?: iconPackState.resolvedAccentsByApp[app.profileKey]
        ?: iconPackState.resolvedAccentsByPackage[app.packageName]
    val accentHex = accentArgb?.let { String.format(Locale.US, "#%08X", it) } ?: noneLabel
    val originLabel = resolvedIcon?.resolutionOrigin?.name ?: noneLabel
    val statusText = when (existingOverride) {
        null -> stringResource(R.string.icons_override_status_auto, originLabel)
        AppIconOverride.ForceSystemDefault -> stringResource(R.string.icons_override_status_system)
        is AppIconOverride.CustomPackDrawable -> stringResource(
            R.string.icons_override_status_custom,
            "${existingOverride.drawableName} (${existingOverride.packPackageName})",
        )
    }

    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(14.dp),
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
    ) {
        Column(
            modifier = Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                val iconBitmap = resolvedIcon?.bitmap
                if (iconBitmap != null) {
                    Image(
                        bitmap = iconBitmap.asImageBitmap(),
                        contentDescription = app.label,
                        modifier = Modifier
                            .size(44.dp)
                            .clip(RoundedCornerShape(10.dp)),
                    )
                } else {
                    Box(
                        modifier = Modifier
                            .size(44.dp)
                            .clip(CircleShape)
                            .background(MaterialTheme.colorScheme.primaryContainer),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            text = app.label.take(1).uppercase(),
                            style = MaterialTheme.typography.titleSmall,
                            color = MaterialTheme.colorScheme.onPrimaryContainer,
                            fontWeight = FontWeight.Bold,
                        )
                    }
                }
                Spacer(modifier = Modifier.width(10.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Text(
                            text = app.label,
                            style = MaterialTheme.typography.bodyMedium,
                            fontWeight = FontWeight.Medium,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f, fill = false),
                        )
                        if (app.isWorkProfile) {
                            Badge(
                                containerColor = MaterialTheme.colorScheme.secondaryContainer,
                                contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
                            ) {
                                Text(
                                    text = stringResource(R.string.apps_work_profile_badge),
                                    modifier = Modifier.padding(horizontal = 4.dp),
                                )
                            }
                        }
                    }
                    Text(
                        text = statusText,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        if (accentArgb != null) {
                            Box(
                                modifier = Modifier
                                    .size(10.dp)
                                    .clip(CircleShape)
                                    .background(Color(accentArgb)),
                            )
                        }
                        Text(
                            text = stringResource(R.string.icons_accent_hex, accentHex),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        if (resolvedIcon?.overrideFallbackActive == true) {
                            Text(
                                text = "• ${stringResource(R.string.icons_override_fallback_note)}",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.tertiary,
                            )
                        }
                    }
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                OutlinedButton(
                    onClick = { component?.let(onPickIcon) },
                    enabled = component != null && iconPackState.activePackPackageName != null,
                    modifier = Modifier.weight(1f),
                    contentPadding = PaddingValues(horizontal = 6.dp, vertical = 4.dp),
                ) {
                    Text(
                        text = stringResource(R.string.icons_btn_pick),
                        style = MaterialTheme.typography.labelSmall,
                        maxLines = 1,
                    )
                }
                OutlinedButton(
                    onClick = { component?.let(onForceSystem) },
                    enabled = component != null,
                    modifier = Modifier.weight(1f),
                    contentPadding = PaddingValues(horizontal = 6.dp, vertical = 4.dp),
                ) {
                    Text(
                        text = stringResource(R.string.icons_btn_force_system),
                        style = MaterialTheme.typography.labelSmall,
                        maxLines = 1,
                    )
                }
                val clearTarget = existingOverrideKey ?: component
                OutlinedButton(
                    onClick = { clearTarget?.let(onClear) },
                    enabled = existingOverride != null && clearTarget != null,
                    modifier = Modifier.weight(0.8f),
                    contentPadding = PaddingValues(horizontal = 6.dp, vertical = 4.dp),
                ) {
                    Text(
                        text = stringResource(R.string.icons_btn_clear),
                        style = MaterialTheme.typography.labelSmall,
                        maxLines = 1,
                    )
                }
            }
        }
    }
}

@Composable
private fun IconOverridePickerDialog(
    target: OverridePickerTarget,
    activePackPackageName: String,
    iconPackRepository: IconPackRepository<Bitmap>,
    onSelectDrawable: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    var query by remember { mutableStateOf("") }
    var matches by remember { mutableStateOf<List<String>>(emptyList()) }

    LaunchedEffect(query, activePackPackageName) {
        matches = iconPackRepository.searchActivePackDrawables(query, limit = 60)
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Text(stringResource(R.string.icons_picker_title, target.app.label))
        },
        text = {
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                OutlinedTextField(
                    value = query,
                    onValueChange = { query = it },
                    label = { Text(stringResource(R.string.icons_picker_search)) },
                    leadingIcon = {
                        Icon(imageVector = SwitchrIcons.Search, contentDescription = null)
                    },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )

                if (matches.isEmpty()) {
                    Text(
                        text = stringResource(R.string.icons_picker_empty),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(vertical = 12.dp),
                    )
                } else {
                    LazyColumn(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(max = 320.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        items(matches, key = { it }) { drawableName ->
                            val previewBitmap by produceState<Bitmap?>(
                                initialValue = null,
                                drawableName,
                                activePackPackageName,
                            ) {
                                value = iconPackRepository.loadActivePackDrawablePreview(drawableName)
                            }
                            Surface(
                                onClick = { onSelectDrawable(drawableName) },
                                shape = RoundedCornerShape(12.dp),
                                color = MaterialTheme.colorScheme.surfaceContainerLow,
                            ) {
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(10.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    val bmp = previewBitmap
                                    if (bmp != null) {
                                        Image(
                                            bitmap = bmp.asImageBitmap(),
                                            contentDescription = drawableName,
                                            modifier = Modifier
                                                .size(36.dp)
                                                .clip(RoundedCornerShape(8.dp)),
                                        )
                                    } else {
                                        Box(
                                            modifier = Modifier
                                                .size(36.dp)
                                                .clip(RoundedCornerShape(8.dp))
                                                .background(MaterialTheme.colorScheme.surfaceContainerHighest),
                                        )
                                    }
                                    Spacer(modifier = Modifier.width(10.dp))
                                    Text(
                                        text = drawableName,
                                        style = MaterialTheme.typography.bodyMedium,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.icons_picker_close))
            }
        },
    )
}

private fun resolveComponentForApp(
    app: LaunchableAppInfo,
    existingOverrides: Map<NormalizedComponent, AppIconOverride>,
): NormalizedComponent? {
    val exact = ComponentInfoParser.normalizeComponentOrNull(app.packageName, app.activityName)
    if (exact != null) return exact
    val existingKey = existingOverrides.keys.firstOrNull { it.packageName == app.packageName }
    if (existingKey != null) return existingKey
    return ComponentInfoParser.normalizeComponentOrNull(
        app.packageName,
        "${app.packageName}.MainActivity",
    )
}
