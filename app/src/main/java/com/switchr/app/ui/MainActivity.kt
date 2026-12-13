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
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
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
import com.switchr.app.trigger.ExtendedBackDelegationMode
import com.switchr.app.trigger.ImeBehavior
import com.switchr.app.trigger.OrientationTriggerProfile
import com.switchr.app.trigger.PinnedSetBinding
import com.switchr.app.trigger.ScreenOrientation
import kotlin.math.roundToInt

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
