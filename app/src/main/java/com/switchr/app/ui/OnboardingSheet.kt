@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)

package com.switchr.app.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.switchr.app.R
import com.switchr.app.mru.UsageStatsPermissionState
import com.switchr.app.privileged.PrivilegedCapabilityState
import com.switchr.app.privileged.ShizukuDiagnosticsSnapshot
import com.switchr.app.privileged.ShizukuPermissionStatus
import com.switchr.app.service.ServiceConnectionState

@Composable
fun OnboardingSheet(
    connectionState: ServiceConnectionState,
    usageStatsPermission: UsageStatsPermissionState,
    privilegedCapability: PrivilegedCapabilityState,
    shizukuDiagnostics: ShizukuDiagnosticsSnapshot = ShizukuDiagnosticsSnapshot(),
    onSetShizukuEnabled: (Boolean) -> Unit = {},
    onRequestShizukuPermission: () -> Unit = {},
    onResetShizukuCircuitBreaker: () -> Unit = {},
    onOpenAppDetailsSettings: () -> Unit,
    onOpenAccessibilitySettings: () -> Unit,
    onOpenUsageAccessSettings: () -> Unit,
    onRefreshBootstrap: () -> Unit,
    onSkip: () -> Unit,
    onFinish: () -> Unit,
    onDismissForSession: () -> Unit,
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    var currentStep by rememberSaveable { mutableStateOf(OnboardingStep.RESTRICTED_SETTINGS) }
    val steps = OnboardingStep.entries
    val stepIndex = steps.indexOf(currentStep).coerceAtLeast(0)

    ModalBottomSheet(
        onDismissRequest = onDismissForSession,
        sheetState = sheetState,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = stringResource(R.string.onboarding_title),
                        style = MaterialTheme.typography.headlineSmall,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Text(
                        text = stringResource(R.string.onboarding_step_indicator, stepIndex + 1),
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                TextButton(onClick = onSkip) {
                    Text(text = stringResource(R.string.onboarding_btn_skip))
                }
            }

            LinearProgressIndicator(
                progress = { (stepIndex + 1).toFloat() / steps.size.toFloat() },
                modifier = Modifier.fillMaxWidth(),
            )

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                steps.forEachIndexed { idx, step ->
                    val satisfied = OnboardingUiStateResolver.isStepSatisfied(
                        step = step,
                        isServiceConnected = connectionState.isConnected,
                        usageStatsPermission = usageStatsPermission,
                        privilegedCapability = privilegedCapability,
                    )
                    val selected = step == currentStep
                    Surface(
                        onClick = { currentStep = step },
                        modifier = Modifier.weight(1f),
                        shape = MaterialTheme.shapes.small,
                        color = when {
                            selected -> MaterialTheme.colorScheme.primaryContainer
                            satisfied -> MaterialTheme.colorScheme.secondaryContainer
                            else -> MaterialTheme.colorScheme.surfaceVariant
                        },
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 8.dp),
                            horizontalArrangement = Arrangement.Center,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            if (satisfied) {
                                Icon(
                                    imageVector = SwitchrIcons.CheckCircle,
                                    contentDescription = null,
                                    modifier = Modifier
                                        .padding(end = 4.dp)
                                        .size(14.dp),
                                    tint = MaterialTheme.colorScheme.primary,
                                )
                            }
                            Text(
                                text = "${idx + 1}",
                                style = MaterialTheme.typography.labelMedium,
                                fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
                            )
                        }
                    }
                }
            }

            val isCurrentSatisfied = OnboardingUiStateResolver.isStepSatisfied(
                step = currentStep,
                isServiceConnected = connectionState.isConnected,
                usageStatsPermission = usageStatsPermission,
                privilegedCapability = privilegedCapability,
            )

            Card(
                modifier = Modifier.fillMaxWidth(),
                colors = CardDefaults.cardColors(
                    containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
                ),
            ) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    val statusLabel = when {
                        currentStep == OnboardingStep.SHIZUKU_OPTIONAL && !isCurrentSatisfied ->
                            stringResource(R.string.onboarding_status_optional)
                        isCurrentSatisfied -> stringResource(R.string.onboarding_status_ready)
                        else -> stringResource(R.string.onboarding_status_pending)
                    }
                    AssistChip(
                        onClick = {},
                        label = { Text(text = statusLabel) },
                        leadingIcon = {
                            Icon(
                                imageVector = if (isCurrentSatisfied) {
                                    SwitchrIcons.CheckCircle
                                } else {
                                    SwitchrIcons.Help
                                },
                                contentDescription = null,
                                modifier = Modifier.size(16.dp),
                            )
                        },
                    )

                    when (currentStep) {
                        OnboardingStep.RESTRICTED_SETTINGS -> {
                            Text(
                                text = stringResource(R.string.onboarding_step1_title),
                                style = MaterialTheme.typography.titleMedium,
                            )
                            Text(
                                text = stringResource(R.string.onboarding_step1_desc),
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            Button(
                                onClick = onOpenAppDetailsSettings,
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Text(text = stringResource(R.string.onboarding_step1_action))
                            }
                        }

                        OnboardingStep.ACCESSIBILITY_SERVICE -> {
                            Text(
                                text = stringResource(R.string.onboarding_step2_title),
                                style = MaterialTheme.typography.titleMedium,
                            )
                            Text(
                                text = stringResource(R.string.onboarding_step2_desc),
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            Button(
                                onClick = onOpenAccessibilitySettings,
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Text(text = stringResource(R.string.onboarding_step2_action))
                            }
                        }

                        OnboardingStep.USAGE_ACCESS -> {
                            Text(
                                text = stringResource(R.string.onboarding_step3_title),
                                style = MaterialTheme.typography.titleMedium,
                            )
                            Text(
                                text = stringResource(R.string.onboarding_step3_desc),
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                Button(
                                    onClick = onOpenUsageAccessSettings,
                                    modifier = Modifier.weight(1f),
                                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 10.dp),
                                ) {
                                    Text(
                                        text = stringResource(R.string.onboarding_step3_action),
                                        style = MaterialTheme.typography.labelMedium,
                                    )
                                }
                                FilledTonalButton(
                                    onClick = onRefreshBootstrap,
                                    modifier = Modifier.weight(1f),
                                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 10.dp),
                                ) {
                                    Text(
                                        text = stringResource(R.string.onboarding_step3_refresh),
                                        style = MaterialTheme.typography.labelMedium,
                                    )
                                }
                            }
                        }

                        OnboardingStep.SHIZUKU_OPTIONAL -> {
                            Text(
                                text = stringResource(R.string.onboarding_step4_title),
                                style = MaterialTheme.typography.titleMedium,
                            )
                            Text(
                                text = stringResource(R.string.onboarding_step4_desc),
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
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
                            val capText = when (privilegedCapability) {
                                PrivilegedCapabilityState.StandardOnly ->
                                    stringResource(R.string.onboarding_shizuku_status_standard)
                                PrivilegedCapabilityState.ShizukuReady ->
                                    stringResource(R.string.onboarding_shizuku_status_ready)
                                is PrivilegedCapabilityState.Degraded ->
                                    stringResource(
                                        R.string.onboarding_shizuku_status_degraded,
                                        privilegedCapability.reason,
                                    )
                            }
                            Text(
                                text = capText,
                                style = MaterialTheme.typography.labelLarge,
                                color = MaterialTheme.colorScheme.primary,
                            )
                            if (shizukuDiagnostics.shizukuEnabled &&
                                shizukuDiagnostics.isBinderAlive &&
                                shizukuDiagnostics.permissionStatus == ShizukuPermissionStatus.PERMISSION_REQUIRED
                            ) {
                                FilledTonalButton(
                                    onClick = onRequestShizukuPermission,
                                    modifier = Modifier.fillMaxWidth(),
                                ) {
                                    Text(stringResource(R.string.shizuku_btn_request_permission))
                                }
                            }
                            if (shizukuDiagnostics.isCircuitBreakerOpen) {
                                OutlinedButton(
                                    onClick = onResetShizukuCircuitBreaker,
                                    modifier = Modifier.fillMaxWidth(),
                                ) {
                                    Text(stringResource(R.string.shizuku_btn_reset_breaker))
                                }
                            }
                        }
                    }
                }
            }

            HorizontalDivider()

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                OutlinedButton(
                    onClick = {
                        if (stepIndex > 0) {
                            currentStep = steps[stepIndex - 1]
                        }
                    },
                    enabled = stepIndex > 0,
                    modifier = Modifier.weight(1f),
                ) {
                    Text(text = stringResource(R.string.onboarding_btn_prev))
                }
                if (stepIndex < steps.lastIndex) {
                    Button(
                        onClick = { currentStep = steps[stepIndex + 1] },
                        modifier = Modifier.weight(1f),
                    ) {
                        Text(text = stringResource(R.string.onboarding_btn_next))
                    }
                } else {
                    Button(
                        onClick = onFinish,
                        modifier = Modifier.weight(1f),
                    ) {
                        Text(text = stringResource(R.string.onboarding_btn_finish))
                    }
                }
            }

            Spacer(modifier = Modifier.height(16.dp))
        }
    }
}
