package com.switchr.app.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.switchr.app.R
import com.switchr.app.privileged.PrivilegedCapabilityState
import com.switchr.app.privileged.ShizukuController
import com.switchr.app.privileged.ShizukuDiagnosticsSnapshot
import com.switchr.app.privileged.SystemBackMutationResult
import com.switchr.app.privileged.SystemBackSuppressionTarget
import com.switchr.app.privileged.WriteSecureSettingsGrantResult
import com.switchr.app.trigger.BackCoexistenceMode
import com.switchr.app.trigger.EdgeRole
import com.switchr.app.trigger.EdgeStripEvaluation
import com.switchr.app.trigger.EdgeTriggerConfig
import com.switchr.app.trigger.EdgeTriggerGeometryCalculator
import com.switchr.app.trigger.EdgeTriggerPersistedState
import com.switchr.app.trigger.ExtendedBackDelegationMode
import com.switchr.app.trigger.ImeBehavior
import com.switchr.app.trigger.OrientationTriggerProfile
import com.switchr.app.trigger.PinnedSetBinding
import com.switchr.app.trigger.ScreenOrientation
import com.switchr.app.trigger.ScreenRect
import kotlin.math.roundToInt
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun TriggerEditorScreen(
    triggerConfig: EdgeTriggerConfig,
    pinnedSetBinding: PinnedSetBinding,
    onApplyLivePreviewConfig: (EdgeTriggerConfig) -> Unit,
    onCommitTriggerConfig: suspend ((EdgeTriggerConfig) -> EdgeTriggerConfig) -> Boolean,
    onSetPinnedSetBinding: (PinnedSetBinding) -> Unit,
    onResetTriggers: () -> Unit,
    modifier: Modifier = Modifier,
    isServiceConnected: Boolean = true,
    shizukuDiagnostics: ShizukuDiagnosticsSnapshot = ShizukuDiagnosticsSnapshot(),
    onRefreshSystemBackState: suspend () -> Unit = {},
    onSetSystemBackSuppression: suspend (SystemBackSuppressionTarget) -> SystemBackMutationResult = {
        SystemBackMutationResult.UnsupportedInStandardMode
    },
    onGrantWriteSecureSettings: suspend () -> WriteSecureSettingsGrantResult = {
        WriteSecureSettingsGrantResult.ShizukuNotReady
    },
    onCopyWriteSecureSettingsAdbCommand: () -> Boolean = { false },
) {
    var selectedOrientation by remember { mutableStateOf(ScreenOrientation.PORTRAIT) }
    var simulateIme by remember { mutableStateOf(false) }
    var isUpdatingSystemBack by remember { mutableStateOf(false) }
    var lastSystemBackMutationError by remember { mutableStateOf<String?>(null) }

    val draftController = remember {
        DraftCommitController(
            initialAuthoritative = triggerConfig,
            mergeCommittedOntoAuthoritative = { committedDraft, currentAuth ->
                EdgeTriggerPersistedState.fromConfig(
                    config = committedDraft,
                    onboardingCompleted = false,
                ).applyToConfig(currentAuth)
            },
        )
    }
    var effectiveConfig by remember { mutableStateOf(draftController.effectiveValue) }
    val activeProfile = effectiveConfig.profileFor(selectedOrientation)

    val coroutineScope = rememberCoroutineScope()
    val latestOrientation by rememberUpdatedState(selectedOrientation)
    val latestApplyPreview by rememberUpdatedState(onApplyLivePreviewConfig)
    val latestCommitConfig by rememberUpdatedState(onCommitTriggerConfig)
    val latestRefreshSystemBack by rememberUpdatedState(onRefreshSystemBackState)
    val latestSetSystemBackSuppression by rememberUpdatedState(onSetSystemBackSuppression)
    val latestGrantWriteSecureSettings by rememberUpdatedState(onGrantWriteSecureSettings)
    val latestCopyWssAdbCommand by rememberUpdatedState(onCopyWriteSecureSettingsAdbCommand)

    LaunchedEffect(triggerConfig) {
        effectiveConfig = draftController.onAuthoritativeUpdated(triggerConfig)
    }

    DisposableEffect(Unit) {
        onDispose {
            if (draftController.hasActiveDraft && !draftController.hasInFlightCommit) {
                val restored = draftController.cancelDraft()
                latestApplyPreview(restored)
            }
        }
    }

    fun updateDraft(transform: (EdgeTriggerConfig) -> EdgeTriggerConfig) {
        val next = draftController.beginOrUpdateDraft(transform)
        effectiveConfig = next
        latestApplyPreview(next)
    }

    fun cancelDraftAndRestorePreview() {
        val hadDraft = draftController.hasActiveDraft
        val restored = draftController.cancelDraft()
        effectiveConfig = restored
        if (hadDraft) {
            latestApplyPreview(restored)
        }
    }

    fun commitActiveDraft() {
        val pending = draftController.beginCommit() ?: return
        if (!coroutineScope.isActive) {
            val restored = draftController.cancelDraft()
            effectiveConfig = restored
            latestApplyPreview(restored)
            return
        }
        val committedValue = pending.value
        coroutineScope.launch(start = CoroutineStart.UNDISPATCHED) {
            val ok = latestCommitConfig { committedValue }
            val resolved = draftController.finishCommit(pending, committed = ok)
            effectiveConfig = resolved
            if (!ok) {
                latestApplyPreview(resolved)
            }
        }
    }

    fun commitDiscrete(transform: (EdgeTriggerConfig) -> EdgeTriggerConfig) {
        cancelDraftAndRestorePreview()
        if (!coroutineScope.isActive) return
        coroutineScope.launch(start = CoroutineStart.UNDISPATCHED) {
            latestCommitConfig(transform)
        }
    }

    val (previewEnv, previewEval) = remember(effectiveConfig, selectedOrientation, simulateIme) {
        TriggerEditorDragMath.evaluatePreview(
            config = effectiveConfig,
            orientation = selectedOrientation,
            simulateIme = simulateIme,
        )
    }

    LazyColumn(
        modifier = modifier.fillMaxSize(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        // 1. 5B Orientation profile selector & auto-pause
        item {
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Text(
                        text = stringResource(R.string.trigger_orientation_section),
                        style = MaterialTheme.typography.titleMedium,
                    )
                    SingleChoiceSegmentedButtonRow(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(IntrinsicSize.Max),
                    ) {
                        SegmentedButton(
                            selected = selectedOrientation == ScreenOrientation.PORTRAIT,
                            onClick = {
                                cancelDraftAndRestorePreview()
                                selectedOrientation = ScreenOrientation.PORTRAIT
                            },
                            shape = SegmentedButtonDefaults.itemShape(index = 0, count = 2),
                            modifier = Modifier.fillMaxHeight(),
                        ) {
                            Text(
                                text = stringResource(R.string.trigger_profile_portrait),
                                maxLines = 1,
                                softWrap = false,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        SegmentedButton(
                            selected = selectedOrientation == ScreenOrientation.LANDSCAPE,
                            onClick = {
                                cancelDraftAndRestorePreview()
                                selectedOrientation = ScreenOrientation.LANDSCAPE
                            },
                            shape = SegmentedButtonDefaults.itemShape(index = 1, count = 2),
                            modifier = Modifier.fillMaxHeight(),
                        ) {
                            Text(
                                text = stringResource(R.string.trigger_profile_landscape),
                                maxLines = 1,
                                softWrap = false,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }

                    val orientationLabel = if (selectedOrientation == ScreenOrientation.PORTRAIT) {
                        stringResource(R.string.trigger_profile_portrait)
                    } else {
                        stringResource(R.string.trigger_profile_landscape)
                    }
                    SwitchRow(
                        label = stringResource(R.string.trigger_profile_enabled, orientationLabel),
                        checked = activeProfile.enabled,
                        onCheckedChange = { enabled ->
                            val targetOrientation = latestOrientation
                            commitDiscrete { current ->
                                updateProfile(current, targetOrientation) { it.copy(enabled = enabled) }
                            }
                        },
                    )
                    SwitchRow(
                        label = stringResource(R.string.trigger_auto_pause_landscape),
                        checked = effectiveConfig.autoPauseInLandscape,
                        onCheckedChange = { paused ->
                            commitDiscrete { it.copy(autoPauseInLandscape = paused) }
                        },
                    )
                }
            }
        }

        // 2. Interactive Visual Canvas Preview
        item {
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = stringResource(R.string.trigger_preview_title),
                            style = MaterialTheme.typography.titleMedium,
                            modifier = Modifier.weight(1f),
                        )
                        FilterChip(
                            selected = simulateIme,
                            onClick = { simulateIme = !simulateIme },
                            leadingIcon = {
                                Icon(
                                    imageVector = SwitchrIcons.Keyboard,
                                    contentDescription = null,
                                )
                            },
                            label = { Text(stringResource(R.string.trigger_preview_simulate_ime)) },
                        )
                    }
                    Text(
                        text = stringResource(R.string.trigger_preview_drag_hint),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )

                    val surfaceVarColor = MaterialTheme.colorScheme.surfaceContainerHighest
                    val outlineColor = MaterialTheme.colorScheme.outline
                    val primaryColor = MaterialTheme.colorScheme.primary
                    val tertiaryColor = MaterialTheme.colorScheme.tertiary
                    val secondaryColor = MaterialTheme.colorScheme.secondary
                    val imeColor = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.24f)
                    val corridorColor = MaterialTheme.colorScheme.tertiaryContainer.copy(alpha = 0.45f)

                    var dragStartTopOffset by remember { mutableFloatStateOf(0f) }
                    var accumulatedDragY by remember { mutableFloatStateOf(0f) }
                    var dragMoved by remember { mutableStateOf(false) }

                    val canvasModifier = if (selectedOrientation == ScreenOrientation.PORTRAIT) {
                        Modifier
                            .width(172.dp)
                            .aspectRatio(1080f / 2424f)
                    } else {
                        Modifier
                            .fillMaxWidth(0.92f)
                            .aspectRatio(2424f / 1080f)
                    }

                    Box(
                        modifier = Modifier.fillMaxWidth(),
                        contentAlignment = Alignment.Center,
                    ) {
                        Canvas(
                            modifier = canvasModifier.pointerInput(selectedOrientation) {
                                detectVerticalDragGestures(
                                    onDragStart = {
                                        dragStartTopOffset = draftController.effectiveValue
                                            .profileFor(latestOrientation)
                                            .topOffsetFraction
                                        accumulatedDragY = 0f
                                        dragMoved = false
                                    },
                                    onVerticalDrag = { change, dragAmount ->
                                        change.consume()
                                        dragMoved = true
                                        accumulatedDragY += dragAmount
                                        val nextTop = TriggerEditorDragMath.computeDraggedTopOffsetFraction(
                                            startTopOffsetFraction = dragStartTopOffset,
                                            deltaYPx = accumulatedDragY,
                                            previewScreenHeightPx = size.height.toFloat(),
                                        )
                                        updateDraft { live ->
                                            updateProfile(live, latestOrientation) { profile ->
                                                profile.copy(topOffsetFraction = nextTop)
                                            }
                                        }
                                    },
                                    onDragEnd = {
                                        if (dragMoved) {
                                            commitActiveDraft()
                                        }
                                    },
                                    onDragCancel = {
                                        if (dragMoved) {
                                            cancelDraftAndRestorePreview()
                                        }
                                    },
                                )
                            },
                        ) {
                            val sw = previewEnv.screenBounds.width.toFloat().coerceAtLeast(1f)
                            val sh = previewEnv.screenBounds.height.toFloat().coerceAtLeast(1f)
                            val scaleX = size.width / sw
                            val scaleY = size.height / sh

                            // Phone body
                            drawRoundRect(
                                color = surfaceVarColor,
                                topLeft = Offset.Zero,
                                size = size,
                                cornerRadius = CornerRadius(14.dp.toPx(), 14.dp.toPx()),
                            )
                            drawRoundRect(
                                color = outlineColor,
                                topLeft = Offset.Zero,
                                size = size,
                                cornerRadius = CornerRadius(14.dp.toPx(), 14.dp.toPx()),
                                style = Stroke(width = 1.5.dp.toPx()),
                            )

                            // Simulated IME and 1B Back gap corridor
                            val imeRect = previewEnv.imeBounds
                            if (simulateIme && imeRect != null) {
                                val imeTopPx = imeRect.top * scaleY
                                val imeHeightPx = imeRect.height * scaleY
                                drawRect(
                                    color = imeColor,
                                    topLeft = Offset(2f, imeTopPx),
                                    size = Size(size.width - 4f, imeHeightPx.coerceAtLeast(1f)),
                                )
                                if (effectiveConfig.imeBehavior == ImeBehavior.TRIM_ABOVE_IME &&
                                    effectiveConfig.imeBackGapDp > 0
                                ) {
                                    val gapPx = EdgeTriggerGeometryCalculator.dpToPx(
                                        effectiveConfig.imeBackGapDp,
                                        previewEnv.density,
                                    ) * scaleY
                                    val corridorTop = (imeTopPx - gapPx).coerceAtLeast(0f)
                                    drawRect(
                                        color = corridorColor,
                                        topLeft = Offset(2f, corridorTop),
                                        size = Size(size.width - 4f, (imeTopPx - corridorTop).coerceAtLeast(0f)),
                                    )
                                }
                            }

                            fun drawStripEvaluation(strip: EdgeStripEvaluation, isLeft: Boolean) {
                                // Delegated Back zones first
                                for (backZone in strip.delegatedBackZones) {
                                    drawScreenRect(
                                        rect = backZone,
                                        scaleX = scaleX,
                                        scaleY = scaleY,
                                        canvasWidth = size.width,
                                        isLeft = isLeft,
                                        minVisualWidthPx = 6.dp.toPx(),
                                        color = secondaryColor.copy(alpha = 0.45f),
                                    )
                                }
                                // Switcher active zone
                                if (strip.isVisible && strip.isSwitcherActive && !strip.bounds.isEmpty) {
                                    val stripColor = if (strip.role == EdgeRole.SLIDEBAR) {
                                        tertiaryColor
                                    } else {
                                        primaryColor
                                    }
                                    drawScreenRect(
                                        rect = strip.bounds,
                                        scaleX = scaleX,
                                        scaleY = scaleY,
                                        canvasWidth = size.width,
                                        isLeft = isLeft,
                                        minVisualWidthPx = 9.dp.toPx(),
                                        color = stripColor.copy(alpha = 0.85f),
                                    )
                                }
                            }

                            drawStripEvaluation(previewEval.leftStrip, isLeft = true)
                            drawStripEvaluation(previewEval.rightStrip, isLeft = false)
                        }
                    }

                    StripStatusLine(
                        edgeLabel = stringResource(R.string.trigger_left_edge_label),
                        strip = previewEval.leftStrip,
                    )
                    StripStatusLine(
                        edgeLabel = stringResource(R.string.trigger_right_edge_label),
                        strip = previewEval.rightStrip,
                    )

                    SwitchRow(
                        label = stringResource(R.string.trigger_preview_diag_overlay),
                        checked = effectiveConfig.diagnosticOverlayVisible,
                        onCheckedChange = { visible ->
                            commitDiscrete { it.copy(diagnosticOverlayVisible = visible) }
                        },
                    )
                }
            }
        }

        // 3. 1C Independent edge roles & pinned set binding
        item {
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Text(
                        text = stringResource(R.string.trigger_roles_section),
                        style = MaterialTheme.typography.titleMedium,
                    )
                    EdgeRoleSelector(
                        label = stringResource(R.string.trigger_left_edge_label),
                        selected = effectiveConfig.leftEdge.role,
                        onSelected = { role ->
                            commitDiscrete { current ->
                                current.copy(leftEdge = current.leftEdge.copy(role = role))
                            }
                        },
                    )
                    EdgeRoleSelector(
                        label = stringResource(R.string.trigger_right_edge_label),
                        selected = effectiveConfig.rightEdge.role,
                        onSelected = { role ->
                            commitDiscrete { current ->
                                current.copy(rightEdge = current.rightEdge.copy(role = role))
                            }
                        },
                    )
                    HorizontalDivider()
                    SwitchRow(
                        label = stringResource(R.string.trigger_pinned_per_edge),
                        checked = pinnedSetBinding == PinnedSetBinding.PER_EDGE,
                        onCheckedChange = { perEdge ->
                            onSetPinnedSetBinding(
                                if (perEdge) PinnedSetBinding.PER_EDGE else PinnedSetBinding.SHARED,
                            )
                        },
                    )
                }
            }
        }

        // 4. Coexistence with System Back & Geometry Controls
        item {
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Text(
                        text = stringResource(R.string.trigger_coexistence_section),
                        style = MaterialTheme.typography.titleMedium,
                    )
                    SingleChoiceSegmentedButtonRow(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(IntrinsicSize.Max),
                    ) {
                        SegmentedButton(
                            selected = effectiveConfig.coexistenceMode == BackCoexistenceMode.STANDARD_200DP_CAP,
                            onClick = {
                                commitDiscrete {
                                    it.copy(coexistenceMode = BackCoexistenceMode.STANDARD_200DP_CAP)
                                }
                            },
                            shape = SegmentedButtonDefaults.itemShape(index = 0, count = 2),
                            modifier = Modifier.fillMaxHeight(),
                        ) {
                            Text(
                                text = stringResource(R.string.trigger_mode_standard),
                                maxLines = 1,
                                softWrap = false,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        SegmentedButton(
                            selected = effectiveConfig.coexistenceMode == BackCoexistenceMode.EXTENDED_ABOVE_200DP,
                            onClick = {
                                commitDiscrete {
                                    it.copy(coexistenceMode = BackCoexistenceMode.EXTENDED_ABOVE_200DP)
                                }
                            },
                            shape = SegmentedButtonDefaults.itemShape(index = 1, count = 2),
                            modifier = Modifier.fillMaxHeight(),
                        ) {
                            Text(
                                text = stringResource(R.string.trigger_mode_extended),
                                maxLines = 1,
                                softWrap = false,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }

                    // Top Offset Slider
                    val topPct = (activeProfile.topOffsetFraction * 100f).roundToInt()
                    Text(
                        text = stringResource(R.string.trigger_slider_top_offset, topPct),
                        style = MaterialTheme.typography.bodyMedium,
                    )
                    Slider(
                        value = activeProfile.topOffsetFraction,
                        onValueChange = { fraction ->
                            if (!fraction.isFinite()) return@Slider
                            val clamped = fraction.coerceIn(0f, OrientationTriggerProfile.MAX_TOP_OFFSET_FRACTION)
                            updateDraft { live ->
                                updateProfile(live, latestOrientation) {
                                    it.copy(topOffsetFraction = clamped)
                                }
                            }
                        },
                        onValueChangeFinished = {
                            commitActiveDraft()
                        },
                        valueRange = 0f..OrientationTriggerProfile.MAX_TOP_OFFSET_FRACTION,
                    )

                    if (effectiveConfig.coexistenceMode == BackCoexistenceMode.STANDARD_200DP_CAP) {
                        Text(
                            text = stringResource(
                                R.string.trigger_slider_std_height,
                                activeProfile.standardHeightDp,
                            ),
                            style = MaterialTheme.typography.bodyMedium,
                        )
                        Slider(
                            value = activeProfile.standardHeightDp.toFloat(),
                            onValueChange = { dpVal ->
                                if (!dpVal.isFinite()) return@Slider
                                val rounded = dpVal.roundToInt().coerceIn(
                                    OrientationTriggerProfile.MIN_STANDARD_HEIGHT_DP,
                                    OrientationTriggerProfile.MAX_STANDARD_HEIGHT_DP,
                                )
                                updateDraft { live ->
                                    updateProfile(live, latestOrientation) {
                                        it.copy(standardHeightDp = rounded)
                                    }
                                }
                            },
                            onValueChangeFinished = {
                                commitActiveDraft()
                            },
                            valueRange = OrientationTriggerProfile.MIN_STANDARD_HEIGHT_DP.toFloat()..
                                OrientationTriggerProfile.MAX_STANDARD_HEIGHT_DP.toFloat(),
                        )
                    } else {
                        WriteSecureSettingsStatusCard(
                            shizukuDiagnostics = shizukuDiagnostics,
                            onGrantWriteSecureSettings = latestGrantWriteSecureSettings,
                            onCopyWriteSecureSettingsAdbCommand = latestCopyWssAdbCommand,
                            onVerifyPermission = latestRefreshSystemBack,
                        )
                        if (shizukuDiagnostics.isSystemBackControlAvailable) {
                            val systemBackState = shizukuDiagnostics.systemBackState
                            LaunchedEffect(
                                shizukuDiagnostics.isSystemBackControlAvailable,
                                shizukuDiagnostics.capabilityState,
                            ) {
                                lastSystemBackMutationError = null
                                if (!shizukuDiagnostics.systemBackState.isKnown && !isUpdatingSystemBack) {
                                    isUpdatingSystemBack = true
                                    try {
                                        latestRefreshSystemBack()
                                    } finally {
                                        isUpdatingSystemBack = false
                                    }
                                }
                            }

                            val blockedLabel = stringResource(R.string.trigger_shizuku_4d_edge_blocked)
                            val activeLabel = stringResource(R.string.trigger_shizuku_4d_edge_active)
                            val unknownLabel = stringResource(R.string.trigger_shizuku_4d_edge_unknown)
                            val leftStatusLabel = when {
                                !systemBackState.isKnown -> unknownLabel
                                systemBackState.isLeftDisabled -> blockedLabel
                                else -> activeLabel
                            }
                            val rightStatusLabel = when {
                                !systemBackState.isKnown -> unknownLabel
                                systemBackState.isRightDisabled -> blockedLabel
                                else -> activeLabel
                            }

                            Card(
                                colors = CardDefaults.cardColors(
                                    containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
                                ),
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Column(
                                    modifier = Modifier.padding(12.dp),
                                    verticalArrangement = Arrangement.spacedBy(8.dp),
                                ) {
                                    Text(
                                        text = stringResource(R.string.trigger_shizuku_4d_title),
                                        style = MaterialTheme.typography.titleSmall,
                                    )
                                    Text(
                                        text = stringResource(R.string.trigger_shizuku_4d_desc),
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                    Text(
                                        text = stringResource(
                                            R.string.trigger_shizuku_4d_status_line,
                                            leftStatusLabel,
                                            rightStatusLabel,
                                        ),
                                        style = MaterialTheme.typography.labelMedium,
                                    )
                                    val displayError = lastSystemBackMutationError ?: systemBackState.lastError
                                    if (displayError != null) {
                                        Text(
                                            text = stringResource(R.string.trigger_shizuku_4d_error_line, displayError),
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.error,
                                        )
                                    }

                                    val targets = listOf(
                                        SystemBackSuppressionTarget.NONE to stringResource(R.string.trigger_shizuku_4d_target_none),
                                        SystemBackSuppressionTarget.LEFT_ONLY to stringResource(R.string.trigger_shizuku_4d_target_left),
                                        SystemBackSuppressionTarget.RIGHT_ONLY to stringResource(R.string.trigger_shizuku_4d_target_right),
                                        SystemBackSuppressionTarget.BOTH_EDGES to stringResource(R.string.trigger_shizuku_4d_target_both),
                                    )
                                    SingleChoiceSegmentedButtonRow(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .height(IntrinsicSize.Max),
                                    ) {
                                        targets.forEachIndexed { index, (target, label) ->
                                            SegmentedButton(
                                                selected = systemBackState.isKnown &&
                                                    systemBackState.activeSuppressionTarget == target,
                                                onClick = {
                                                    if (isUpdatingSystemBack) return@SegmentedButton
                                                    coroutineScope.launch(start = CoroutineStart.UNDISPATCHED) {
                                                        isUpdatingSystemBack = true
                                                        try {
                                                            when (val res = latestSetSystemBackSuppression(target)) {
                                                                is SystemBackMutationResult.Applied -> {
                                                                    lastSystemBackMutationError = null
                                                                }
                                                                SystemBackMutationResult.UnsupportedInStandardMode -> {
                                                                    lastSystemBackMutationError = "unsupported_in_standard_mode"
                                                                }
                                                                is SystemBackMutationResult.FailedSafe -> {
                                                                    lastSystemBackMutationError = res.reason
                                                                }
                                                            }
                                                        } finally {
                                                            isUpdatingSystemBack = false
                                                        }
                                                    }
                                                },
                                                enabled = !isUpdatingSystemBack &&
                                                    (isServiceConnected || target == SystemBackSuppressionTarget.NONE),
                                                shape = SegmentedButtonDefaults.itemShape(
                                                    index = index,
                                                    count = targets.size,
                                                ),
                                                icon = {},
                                                modifier = Modifier.fillMaxHeight(),
                                            ) {
                                                Text(
                                                    text = label,
                                                    maxLines = 1,
                                                    softWrap = false,
                                                    overflow = TextOverflow.Ellipsis,
                                                )
                                            }
                                        }
                                    }

                                    val showLockoutWarning =
                                        (systemBackState.isLeftDisabled && (
                                            !isServiceConnected || (
                                                effectiveConfig.extendedBackDelegationMode != ExtendedBackDelegationMode.LEFT_ONLY &&
                                                    effectiveConfig.extendedBackDelegationMode != ExtendedBackDelegationMode.BOTH_EDGES
                                                )
                                            )) ||
                                        (systemBackState.isRightDisabled && (
                                            !isServiceConnected || (
                                                effectiveConfig.extendedBackDelegationMode != ExtendedBackDelegationMode.RIGHT_ONLY &&
                                                    effectiveConfig.extendedBackDelegationMode != ExtendedBackDelegationMode.BOTH_EDGES
                                                )
                                            ))
                                    if (showLockoutWarning) {
                                        Card(
                                            colors = CardDefaults.cardColors(
                                                containerColor = MaterialTheme.colorScheme.errorContainer,
                                            ),
                                            modifier = Modifier.fillMaxWidth(),
                                        ) {
                                            Text(
                                                text = stringResource(R.string.trigger_shizuku_4d_lockout_warning),
                                                style = MaterialTheme.typography.bodySmall,
                                                color = MaterialTheme.colorScheme.onErrorContainer,
                                                modifier = Modifier.padding(10.dp),
                                            )
                                        }
                                    }

                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                                    ) {
                                        OutlinedButton(
                                            onClick = {
                                                if (isUpdatingSystemBack) return@OutlinedButton
                                                coroutineScope.launch(start = CoroutineStart.UNDISPATCHED) {
                                                    isUpdatingSystemBack = true
                                                    try {
                                                        when (val res = latestSetSystemBackSuppression(SystemBackSuppressionTarget.NONE)) {
                                                            is SystemBackMutationResult.Applied -> {
                                                                lastSystemBackMutationError = null
                                                            }
                                                            SystemBackMutationResult.UnsupportedInStandardMode -> {
                                                                lastSystemBackMutationError = "unsupported_in_standard_mode"
                                                            }
                                                            is SystemBackMutationResult.FailedSafe -> {
                                                                lastSystemBackMutationError = res.reason
                                                            }
                                                        }
                                                    } finally {
                                                        isUpdatingSystemBack = false
                                                    }
                                                }
                                            },
                                            enabled = !isUpdatingSystemBack,
                                            modifier = Modifier.weight(1f),
                                        ) {
                                            Text(
                                                text = stringResource(R.string.trigger_shizuku_4d_btn_restore),
                                                maxLines = 1,
                                                softWrap = false,
                                                overflow = TextOverflow.Ellipsis,
                                            )
                                        }
                                        OutlinedButton(
                                            onClick = {
                                                if (isUpdatingSystemBack) return@OutlinedButton
                                                lastSystemBackMutationError = null
                                                coroutineScope.launch(start = CoroutineStart.UNDISPATCHED) {
                                                    isUpdatingSystemBack = true
                                                    try {
                                                        latestRefreshSystemBack()
                                                    } finally {
                                                        isUpdatingSystemBack = false
                                                    }
                                                }
                                            },
                                            enabled = !isUpdatingSystemBack,
                                            modifier = Modifier.weight(1f),
                                        ) {
                                            Text(
                                                text = stringResource(R.string.trigger_shizuku_4d_btn_verify),
                                                maxLines = 1,
                                                softWrap = false,
                                                overflow = TextOverflow.Ellipsis,
                                            )
                                        }
                                    }
                                }
                            }
                        } else {
                            Card(
                                colors = CardDefaults.cardColors(
                                    containerColor = MaterialTheme.colorScheme.secondaryContainer,
                                ),
                            ) {
                                Text(
                                    text = stringResource(R.string.trigger_extended_adb_guide),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSecondaryContainer,
                                    modifier = Modifier.padding(12.dp),
                                )
                            }
                        }

                        Text(
                            text = stringResource(R.string.trigger_extended_presets_label),
                            style = MaterialTheme.typography.labelLarge,
                        )
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            val presetLabels = listOf(
                                stringResource(R.string.trigger_preset_one_third),
                                stringResource(R.string.trigger_preset_half),
                                stringResource(R.string.trigger_preset_two_thirds),
                                stringResource(R.string.trigger_preset_full),
                            )
                            TriggerEditorDragMath.EXTENDED_PRESETS.forEachIndexed { idx, presetFraction ->
                                val selected = kotlin.math.abs(activeProfile.extendedHeightFraction - presetFraction) < 0.02f
                                FilterChip(
                                    selected = selected,
                                    onClick = {
                                        val targetOrientation = latestOrientation
                                        commitDiscrete { current ->
                                            updateProfile(current, targetOrientation) {
                                                it.copy(extendedHeightFraction = presetFraction)
                                            }
                                        }
                                    },
                                    label = { Text(presetLabels[idx]) },
                                )
                            }
                        }

                        val extPct = (activeProfile.extendedHeightFraction * 100f).roundToInt()
                        Text(
                            text = stringResource(R.string.trigger_slider_ext_height, extPct),
                            style = MaterialTheme.typography.bodyMedium,
                        )
                        Slider(
                            value = activeProfile.extendedHeightFraction,
                            onValueChange = { fraction ->
                                if (!fraction.isFinite()) return@Slider
                                val clamped = fraction.coerceIn(
                                    OrientationTriggerProfile.MIN_EXTENDED_HEIGHT_FRACTION,
                                    1.0f,
                                )
                                updateDraft { live ->
                                    updateProfile(live, latestOrientation) {
                                        it.copy(extendedHeightFraction = clamped)
                                    }
                                }
                            },
                            onValueChangeFinished = {
                                commitActiveDraft()
                            },
                            valueRange = OrientationTriggerProfile.MIN_EXTENDED_HEIGHT_FRACTION..1.0f,
                        )

                        Text(
                            text = stringResource(R.string.trigger_extended_delegation_section),
                            style = MaterialTheme.typography.labelLarge,
                        )
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            val delegationOptions = listOf(
                                ExtendedBackDelegationMode.OFF to stringResource(R.string.trigger_delegation_off),
                                ExtendedBackDelegationMode.LEFT_ONLY to stringResource(R.string.trigger_delegation_left),
                                ExtendedBackDelegationMode.RIGHT_ONLY to stringResource(R.string.trigger_delegation_right),
                                ExtendedBackDelegationMode.BOTH_EDGES to stringResource(R.string.trigger_delegation_both),
                            )
                            delegationOptions.forEach { (mode, label) ->
                                FilterChip(
                                    selected = effectiveConfig.extendedBackDelegationMode == mode,
                                    onClick = {
                                        commitDiscrete { it.copy(extendedBackDelegationMode = mode) }
                                    },
                                    label = { Text(label) },
                                )
                            }
                        }
                    }

                    Text(
                        text = stringResource(R.string.trigger_slider_thickness, activeProfile.thicknessDp),
                        style = MaterialTheme.typography.bodyMedium,
                    )
                    Slider(
                        value = activeProfile.thicknessDp.toFloat(),
                        onValueChange = { dpVal ->
                            if (!dpVal.isFinite()) return@Slider
                            val rounded = dpVal.roundToInt().coerceIn(
                                OrientationTriggerProfile.MIN_THICKNESS_DP,
                                OrientationTriggerProfile.MAX_THICKNESS_DP,
                            )
                            updateDraft { live ->
                                updateProfile(live, latestOrientation) {
                                    it.copy(thicknessDp = rounded)
                                }
                            }
                        },
                        onValueChangeFinished = {
                            commitActiveDraft()
                        },
                        valueRange = OrientationTriggerProfile.MIN_THICKNESS_DP.toFloat()..
                            OrientationTriggerProfile.MAX_THICKNESS_DP.toFloat(),
                    )

                    SwitchRow(
                        label = stringResource(R.string.trigger_auto_hide_fullscreen),
                        checked = effectiveConfig.autoHideInFullscreen,
                        onCheckedChange = { hide ->
                            commitDiscrete { it.copy(autoHideInFullscreen = hide) }
                        },
                    )
                    SwitchRow(
                        label = stringResource(R.string.trigger_system_gesture_exclusion),
                        checked = effectiveConfig.requestSystemGestureExclusion,
                        onCheckedChange = { enabled ->
                            commitDiscrete { it.copy(requestSystemGestureExclusion = enabled) }
                        },
                    )
                }
            }
        }

        // 5. 1B IME Policy & Back Gap
        item {
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Text(
                        text = stringResource(R.string.trigger_ime_section),
                        style = MaterialTheme.typography.titleMedium,
                    )
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        val imeOptions = listOf(
                            ImeBehavior.TRIM_ABOVE_IME to stringResource(R.string.trigger_ime_trim),
                            ImeBehavior.HIDE to stringResource(R.string.trigger_ime_hide),
                            ImeBehavior.DISABLED to stringResource(R.string.trigger_ime_disabled),
                        )
                        imeOptions.forEach { (behavior, label) ->
                            FilterChip(
                                selected = effectiveConfig.imeBehavior == behavior,
                                onClick = {
                                    commitDiscrete { it.copy(imeBehavior = behavior) }
                                },
                                label = { Text(label) },
                            )
                        }
                    }

                    if (effectiveConfig.imeBehavior == ImeBehavior.TRIM_ABOVE_IME) {
                        Text(
                            text = stringResource(R.string.trigger_slider_ime_gap, effectiveConfig.imeBackGapDp),
                            style = MaterialTheme.typography.bodyMedium,
                        )
                        Slider(
                            value = effectiveConfig.imeBackGapDp.toFloat(),
                            onValueChange = { gap ->
                                if (!gap.isFinite()) return@Slider
                                val rounded = gap.roundToInt().coerceIn(0, EdgeTriggerConfig.MAX_IME_BACK_GAP_DP)
                                updateDraft { live ->
                                    live.copy(imeBackGapDp = rounded)
                                }
                            },
                            onValueChangeFinished = {
                                commitActiveDraft()
                            },
                            valueRange = 0f..EdgeTriggerConfig.MAX_IME_BACK_GAP_DP.toFloat(),
                        )
                    }
                }
            }
        }

        item {
            OutlinedButton(
                onClick = {
                    cancelDraftAndRestorePreview()
                    onResetTriggers()
                },
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(stringResource(R.string.trigger_reset_btn))
            }
            Spacer(modifier = Modifier.height(8.dp))
        }
    }
}

@Composable
private fun EdgeRoleSelector(
    label: String,
    selected: EdgeRole,
    onSelected: (EdgeRole) -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelLarge,
        )
        SingleChoiceSegmentedButtonRow(
            modifier = Modifier
                .fillMaxWidth()
                .height(IntrinsicSize.Max),
        ) {
            val roles = listOf(
                EdgeRole.SLIDE to stringResource(R.string.trigger_role_slide),
                EdgeRole.SLIDEBAR to stringResource(R.string.trigger_role_slidebar),
                EdgeRole.DISABLED to stringResource(R.string.trigger_role_disabled),
            )
            roles.forEachIndexed { index, (role, roleLabel) ->
                SegmentedButton(
                    selected = selected == role,
                    onClick = { onSelected(role) },
                    shape = SegmentedButtonDefaults.itemShape(index = index, count = roles.size),
                    modifier = Modifier.fillMaxHeight(),
                ) {
                    Text(
                        text = roleLabel,
                        maxLines = 1,
                        softWrap = false,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
    }
}

@Composable
private fun StripStatusLine(
    edgeLabel: String,
    strip: EdgeStripEvaluation,
) {
    val roleName = when (strip.role) {
        EdgeRole.SLIDE -> stringResource(R.string.trigger_role_slide)
        EdgeRole.SLIDEBAR -> stringResource(R.string.trigger_role_slidebar)
        EdgeRole.DISABLED -> stringResource(R.string.trigger_role_disabled)
    }
    val statusDetail = when {
        strip.isVisible && strip.isSwitcherActive -> {
            val backSuffix = if (strip.delegatedBackZones.isNotEmpty()) {
                stringResource(R.string.trigger_preview_back_zones_suffix, strip.delegatedBackZones.size)
            } else {
                ""
            }
            stringResource(R.string.trigger_preview_status_active, strip.effectiveHeightDp, backSuffix)
        }
        strip.isVisible -> {
            stringResource(R.string.trigger_preview_status_back_only, strip.suppressionReason.name)
        }
        else -> {
            stringResource(R.string.trigger_preview_status_suppressed, strip.suppressionReason.name)
        }
    }

    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text(
            text = stringResource(R.string.trigger_preview_strip_status, edgeLabel, roleName, statusDetail),
            style = MaterialTheme.typography.bodySmall,
            fontWeight = FontWeight.Medium,
        )
        if (strip.isShiftedByIme) {
            Text(
                text = stringResource(R.string.trigger_preview_ime_shifted),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.tertiary,
            )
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
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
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
internal fun WriteSecureSettingsStatusCard(
    shizukuDiagnostics: ShizukuDiagnosticsSnapshot,
    onGrantWriteSecureSettings: suspend () -> WriteSecureSettingsGrantResult,
    onCopyWriteSecureSettingsAdbCommand: () -> Boolean,
    onVerifyPermission: (suspend () -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    Card(
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
        ),
        modifier = modifier.fillMaxWidth(),
    ) {
        WriteSecureSettingsSection(
            shizukuDiagnostics = shizukuDiagnostics,
            onGrantWriteSecureSettings = onGrantWriteSecureSettings,
            onCopyWriteSecureSettingsAdbCommand = onCopyWriteSecureSettingsAdbCommand,
            onVerifyPermission = onVerifyPermission,
            modifier = Modifier.padding(12.dp),
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun WriteSecureSettingsSection(
    shizukuDiagnostics: ShizukuDiagnosticsSnapshot,
    onGrantWriteSecureSettings: suspend () -> WriteSecureSettingsGrantResult,
    onCopyWriteSecureSettingsAdbCommand: () -> Boolean,
    onVerifyPermission: (suspend () -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    val coroutineScope = rememberCoroutineScope()
    val context = LocalContext.current
    val adbCommand = remember(context.packageName) {
        runCatching { ShizukuController.buildAdbGrantWriteSecureSettingsCommand(context.packageName) }
            .getOrElse { ShizukuController.buildAdbGrantWriteSecureSettingsCommand() }
    }
    var isGranting by remember { mutableStateOf(false) }
    var isVerifying by remember { mutableStateOf(false) }
    var feedbackText by remember { mutableStateOf<String?>(null) }
    var feedbackIsError by remember { mutableStateOf(false) }

    val grantedMsg = stringResource(R.string.wss_feedback_granted)
    val alreadyGrantedMsg = stringResource(R.string.wss_feedback_already_granted)
    val notReadyMsg = stringResource(R.string.wss_feedback_shizuku_not_ready)
    val copiedMsg = stringResource(R.string.wss_btn_copied_adb)
    val clipboardErrMsg = stringResource(R.string.wss_feedback_clipboard_error)
    val failedTemplate = stringResource(R.string.wss_feedback_failed)
    val latestGrant by rememberUpdatedState(onGrantWriteSecureSettings)
    val latestCopy by rememberUpdatedState(onCopyWriteSecureSettingsAdbCommand)
    val latestVerify by rememberUpdatedState(onVerifyPermission)

    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(
            text = stringResource(R.string.wss_section_title),
            style = MaterialTheme.typography.titleSmall,
        )
        Text(
            text = stringResource(
                if (shizukuDiagnostics.isWriteSecureSettingsGranted) {
                    R.string.wss_status_granted
                } else {
                    R.string.wss_status_pending
                },
            ),
            style = MaterialTheme.typography.labelMedium,
            color = if (shizukuDiagnostics.isWriteSecureSettingsGranted) {
                MaterialTheme.colorScheme.primary
            } else {
                MaterialTheme.colorScheme.onSurfaceVariant
            },
        )
        Text(
            text = stringResource(R.string.wss_desc),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )

        if (!shizukuDiagnostics.isWriteSecureSettingsGranted) {
            if (shizukuDiagnostics.capabilityState is PrivilegedCapabilityState.ShizukuReady) {
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    FilledTonalButton(
                        onClick = {
                            if (isGranting || !coroutineScope.isActive) return@FilledTonalButton
                            coroutineScope.launch(start = CoroutineStart.UNDISPATCHED) {
                                isGranting = true
                                try {
                                    when (val res = latestGrant()) {
                                        WriteSecureSettingsGrantResult.Granted -> {
                                            feedbackText = grantedMsg
                                            feedbackIsError = false
                                        }
                                        WriteSecureSettingsGrantResult.AlreadyGranted -> {
                                            feedbackText = alreadyGrantedMsg
                                            feedbackIsError = false
                                        }
                                        WriteSecureSettingsGrantResult.ShizukuNotReady -> {
                                            feedbackText = notReadyMsg
                                            feedbackIsError = true
                                        }
                                        is WriteSecureSettingsGrantResult.FailedSafe -> {
                                            feedbackText = String.format(java.util.Locale.ROOT, failedTemplate, res.reason)
                                            feedbackIsError = true
                                        }
                                    }
                                } finally {
                                    isGranting = false
                                }
                            }
                        },
                        enabled = !isGranting && !isVerifying,
                    ) {
                        Text(
                            text = stringResource(
                                if (isGranting) R.string.wss_btn_granting else R.string.wss_btn_grant_shizuku,
                            ),
                        )
                    }
                    if (latestVerify != null) {
                        OutlinedButton(
                            onClick = {
                                val verifyFn = latestVerify ?: return@OutlinedButton
                                if (isVerifying || isGranting || !coroutineScope.isActive) return@OutlinedButton
                                coroutineScope.launch(start = CoroutineStart.UNDISPATCHED) {
                                    isVerifying = true
                                    try {
                                        verifyFn()
                                    } finally {
                                        isVerifying = false
                                    }
                                }
                            },
                            enabled = !isGranting && !isVerifying,
                        ) {
                            Text(stringResource(R.string.trigger_shizuku_4d_btn_verify))
                        }
                    }
                }
            } else {
                Text(
                    text = stringResource(R.string.wss_adb_hint),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(8.dp),
                    color = MaterialTheme.colorScheme.surfaceContainerLow,
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                ) {
                    Text(
                        text = adbCommand,
                        style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                        modifier = Modifier.padding(10.dp),
                    )
                }
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    OutlinedButton(
                        onClick = {
                            val copied = latestCopy()
                            feedbackText = if (copied) copiedMsg else clipboardErrMsg
                            feedbackIsError = !copied
                        },
                    ) {
                        Text(stringResource(R.string.wss_btn_copy_adb))
                    }
                    if (latestVerify != null) {
                        OutlinedButton(
                            onClick = {
                                val verifyFn = latestVerify ?: return@OutlinedButton
                                if (isVerifying || !coroutineScope.isActive) return@OutlinedButton
                                coroutineScope.launch(start = CoroutineStart.UNDISPATCHED) {
                                    isVerifying = true
                                    try {
                                        verifyFn()
                                    } finally {
                                        isVerifying = false
                                    }
                                }
                            },
                            enabled = !isVerifying,
                        ) {
                            Text(stringResource(R.string.trigger_shizuku_4d_btn_verify))
                        }
                    }
                }
            }
        }

        if (feedbackText != null) {
            Text(
                text = feedbackText!!,
                style = MaterialTheme.typography.bodySmall,
                color = if (feedbackIsError) {
                    MaterialTheme.colorScheme.error
                } else {
                    MaterialTheme.colorScheme.primary
                },
            )
        }
    }
}

private fun updateProfile(
    config: EdgeTriggerConfig,
    orientation: ScreenOrientation,
    transform: (OrientationTriggerProfile) -> OrientationTriggerProfile,
): EdgeTriggerConfig = if (orientation == ScreenOrientation.PORTRAIT) {
    config.copy(portraitProfile = transform(config.portraitProfile))
} else {
    config.copy(landscapeProfile = transform(config.landscapeProfile))
}

private fun androidx.compose.ui.graphics.drawscope.DrawScope.drawScreenRect(
    rect: ScreenRect,
    scaleX: Float,
    scaleY: Float,
    canvasWidth: Float,
    isLeft: Boolean,
    minVisualWidthPx: Float,
    color: Color,
) {
    if (rect.isEmpty) return
    val top = (rect.top * scaleY).coerceIn(0f, size.height)
    val height = (rect.height * scaleY).coerceAtLeast(2f)
    val scaledWidth = (rect.width * scaleX).coerceAtLeast(minVisualWidthPx)
    val left = if (isLeft) 0f else (canvasWidth - scaledWidth).coerceAtLeast(0f)
    drawRoundRect(
        color = color,
        topLeft = Offset(left, top),
        size = Size(scaledWidth, height.coerceAtMost(size.height - top)),
        cornerRadius = CornerRadius(4.dp.toPx(), 4.dp.toPx()),
    )
}
