package com.switchr.app.ui

import android.content.Intent
import android.os.Bundle
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.switchr.app.R
import com.switchr.app.service.ServiceConnectionState
import com.switchr.app.service.SwitchrAccessibilityService
import com.switchr.app.trigger.BackCoexistenceMode
import com.switchr.app.trigger.EdgeBehaviorConfig
import com.switchr.app.trigger.EdgeExclusionMode
import com.switchr.app.trigger.EdgeRole
import com.switchr.app.trigger.EdgeStripRuntimeState
import com.switchr.app.trigger.EdgeTriggerConfig
import com.switchr.app.trigger.EdgeTriggerDiagnosticsState
import com.switchr.app.trigger.ImeBehavior
import com.switchr.app.trigger.PinnedSetBinding

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            SwitchrTheme {
                val connectionState by SwitchrAccessibilityService.connectionState.collectAsStateWithLifecycle()
                val triggerConfig by SwitchrAccessibilityService.triggerConfig.collectAsStateWithLifecycle()
                val triggerDiagnostics by SwitchrAccessibilityService.triggerDiagnostics.collectAsStateWithLifecycle()
                MainStatusScreen(
                    connectionState = connectionState,
                    triggerConfig = triggerConfig,
                    triggerDiagnostics = triggerDiagnostics,
                    ownPackageName = packageName,
                    onOpenAccessibilitySettings = {
                        runCatching {
                            val intent = Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).apply {
                                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                            }
                            startActivity(intent)
                        }
                    },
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
    ownPackageName: String,
    onOpenAccessibilitySettings: () -> Unit,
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

                EmpiricalTelemetryCard(diagnostics = triggerDiagnostics)

                CalibrationControlsCard(
                    config = triggerConfig,
                    diagnostics = triggerDiagnostics,
                    ownPackageName = ownPackageName,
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
private fun EmpiricalTelemetryCard(diagnostics: EdgeTriggerDiagnosticsState) {
    val noneLabel = stringResource(R.string.spike_value_none)
    val yesLabel = stringResource(R.string.spike_value_yes)
    val noLabel = stringResource(R.string.spike_value_no)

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
                    )
                } else {
                    stringResource(R.string.spike_ime_hidden)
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
                text = stringResource(
                    R.string.spike_coexistence_status,
                    if (diagnostics.coexistenceMode == BackCoexistenceMode.PLAN_A_OVERLAY_EXCLUSION) {
                        stringResource(R.string.spike_plan_a_label)
                    } else {
                        stringResource(R.string.spike_plan_b_label)
                    },
                    if (diagnostics.isPassthroughApiSupported) yesLabel else noLabel,
                    if (diagnostics.isPassthroughRegionActive) yesLabel else noLabel,
                    diagnostics.passthroughRects.size,
                ),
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
                ),
                style = MaterialTheme.typography.bodyMedium,
            )

            val lastSwipe = diagnostics.lastSwipe
            Text(
                text = if (lastSwipe != null) {
                    stringResource(
                        R.string.spike_last_swipe_detail,
                        lastSwipe.sequenceId,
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
    val text = if (strip.isVisible) {
        stringResource(
            R.string.spike_strip_visible,
            strip.edge.name,
            strip.role.name,
            strip.pinnedSetSlot.name,
            strip.bounds.left,
            strip.bounds.top,
            strip.bounds.right,
            strip.bounds.bottom,
        )
    } else {
        stringResource(
            R.string.spike_strip_suppressed,
            strip.edge.name,
            strip.role.name,
            strip.pinnedSetSlot.name,
            strip.suppressionReason.name,
        )
    }
    Text(text = text, style = MaterialTheme.typography.bodySmall)
}

@Composable
private fun CalibrationControlsCard(
    config: EdgeTriggerConfig,
    diagnostics: EdgeTriggerDiagnosticsState,
    ownPackageName: String,
) {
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
                    label = stringResource(R.string.spike_plan_a_label),
                    selected = config.coexistenceMode == BackCoexistenceMode.PLAN_A_OVERLAY_EXCLUSION,
                    modifier = Modifier.weight(1f),
                    onClick = {
                        SwitchrAccessibilityService.updateTriggerConfig {
                            it.copy(coexistenceMode = BackCoexistenceMode.PLAN_A_OVERLAY_EXCLUSION)
                        }
                    },
                )
                SelectableOptionButton(
                    label = stringResource(R.string.spike_plan_b_label),
                    selected = config.coexistenceMode == BackCoexistenceMode.PLAN_B_PASSTHROUGH_CALIBRATED,
                    modifier = Modifier.weight(1f),
                    onClick = {
                        SwitchrAccessibilityService.updateTriggerConfig {
                            it.copy(coexistenceMode = BackCoexistenceMode.PLAN_B_PASSTHROUGH_CALIBRATED)
                        }
                    },
                )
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

            Text(
                text = stringResource(R.string.spike_plan_b_buffer_label),
                style = MaterialTheme.typography.bodySmall,
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                listOf(
                    0 to R.string.spike_buffer_0_dp,
                    24 to R.string.spike_buffer_24_dp,
                    48 to R.string.spike_buffer_48_dp,
                ).forEach { (bufferDp, labelRes) ->
                    SelectableOptionButton(
                        label = stringResource(labelRes),
                        selected = config.planBBottomExtraBufferDp == bufferDp,
                        modifier = Modifier.weight(1f),
                        onClick = {
                            SwitchrAccessibilityService.updateTriggerConfig {
                                it.copy(planBBottomExtraBufferDp = bufferDp)
                            }
                        },
                    )
                }
            }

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
                    SwitchrAccessibilityService.updateTriggerConfig {
                        it.copy(
                            leftEdge = it.leftEdge.copy(pinnedSetBinding = nextBinding),
                            rightEdge = it.rightEdge.copy(pinnedSetBinding = nextBinding),
                        )
                    }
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
                        toggleLeftOnlyExclusion(externalTarget)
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
                onClick = { toggleLeftOnlyExclusion(ownPackageName) },
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(text = stringResource(R.string.spike_toggle_left_only_switchr))
            }

            OutlinedButton(
                onClick = { SwitchrAccessibilityService.resetTriggerConfig() },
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
