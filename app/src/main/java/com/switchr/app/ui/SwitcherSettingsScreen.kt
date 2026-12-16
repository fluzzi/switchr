package com.switchr.app.ui

import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Card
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
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.switchr.app.R
import com.switchr.app.mru.MruRuntimeSnapshot
import com.switchr.app.privileged.AppLaunchTransitionMode
import com.switchr.app.privileged.PrivilegedCapabilityState
import com.switchr.app.render.EdgeDiagonalAction
import com.switchr.app.render.SlideVerticalAction
import com.switchr.app.render.SlideVisualPreset
import com.switchr.app.render.SwitcherConfig
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

private enum class SwitcherPreviewSurface {
    SLIDE,
    SLIDEBAR,
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun SwitcherSettingsScreen(
    switcherConfig: SwitcherConfig,
    privilegedCapability: PrivilegedCapabilityState,
    mruSnapshot: MruRuntimeSnapshot,
    onApplyLivePreviewConfig: (SwitcherConfig) -> Unit,
    onCommitSwitcherConfig: suspend ((SwitcherConfig) -> SwitcherConfig) -> Boolean,
    onResetSwitcher: () -> Unit,
    notificationListenerGranted: Boolean = false,
    onOpenNotificationListenerSettings: () -> Unit = {},
    modifier: Modifier = Modifier,
) {
    val draftController = remember { DraftCommitController(switcherConfig) }
    var effectiveConfig by remember { mutableStateOf(draftController.effectiveValue) }
    var previewSurface by remember { mutableStateOf(SwitcherPreviewSurface.SLIDE) }
    var simulatedZone by remember { mutableStateOf(SlidePreviewZone.CENTER) }
    var slidebarExpandedPreview by remember { mutableStateOf(true) }

    val coroutineScope = rememberCoroutineScope()
    val latestApplyPreview by rememberUpdatedState(onApplyLivePreviewConfig)
    val latestCommitConfig by rememberUpdatedState(onCommitSwitcherConfig)

    LaunchedEffect(switcherConfig) {
        effectiveConfig = draftController.onAuthoritativeUpdated(switcherConfig)
    }

    DisposableEffect(Unit) {
        onDispose {
            if (draftController.hasActiveDraft && !draftController.hasInFlightCommit) {
                val restored = draftController.cancelDraft()
                latestApplyPreview(restored)
            }
        }
    }

    fun updateDraft(transform: (SwitcherConfig) -> SwitcherConfig) {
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

    fun commitDiscrete(transform: (SwitcherConfig) -> SwitcherConfig) {
        cancelDraftAndRestorePreview()
        if (!coroutineScope.isActive) return
        coroutineScope.launch(start = CoroutineStart.UNDISPATCHED) {
            latestCommitConfig(transform)
        }
    }

    val previewState = remember(effectiveConfig, privilegedCapability, mruSnapshot) {
        SwitcherLivePreviewModel.build(
            config = effectiveConfig,
            capability = privilegedCapability,
            mruSnapshot = mruSnapshot,
        )
    }

    LazyColumn(
        modifier = modifier.fillMaxSize(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        // 1. Live Preview Card
        item {
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Text(
                        text = stringResource(R.string.switcher_preview_title),
                        style = MaterialTheme.typography.titleMedium,
                    )
                    SingleChoiceSegmentedButtonRow(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(IntrinsicSize.Max),
                    ) {
                        SegmentedButton(
                            selected = previewSurface == SwitcherPreviewSurface.SLIDE,
                            onClick = { previewSurface = SwitcherPreviewSurface.SLIDE },
                            shape = SegmentedButtonDefaults.itemShape(index = 0, count = 2),
                            modifier = Modifier.fillMaxHeight(),
                        ) {
                            Text(
                                text = stringResource(R.string.switcher_preview_tab_slide),
                                maxLines = 1,
                                softWrap = false,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        SegmentedButton(
                            selected = previewSurface == SwitcherPreviewSurface.SLIDEBAR,
                            onClick = { previewSurface = SwitcherPreviewSurface.SLIDEBAR },
                            shape = SegmentedButtonDefaults.itemShape(index = 1, count = 2),
                            modifier = Modifier.fillMaxHeight(),
                        ) {
                            Text(
                                text = stringResource(R.string.switcher_preview_tab_slidebar),
                                maxLines = 1,
                                softWrap = false,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }

                    if (previewSurface == SwitcherPreviewSurface.SLIDE) {
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            val zoneOptions = listOf(
                                SlidePreviewZone.CENTER to stringResource(R.string.switcher_preview_sim_center),
                                SlidePreviewZone.TOP_UP to stringResource(
                                    R.string.switcher_preview_sim_up,
                                    previewState.swipeUpThresholdDp.roundToInt(),
                                ),
                                SlidePreviewZone.BOTTOM_DOWN to stringResource(
                                    R.string.switcher_preview_sim_down,
                                    previewState.swipeDownThresholdDp.roundToInt(),
                                ),
                                SlidePreviewZone.OPPOSITE_CLOSE to stringResource(R.string.switcher_preview_sim_close),
                            )
                            zoneOptions.forEach { (zone, label) ->
                                FilterChip(
                                    selected = simulatedZone == zone,
                                    onClick = { simulatedZone = zone },
                                    label = { Text(label) },
                                )
                            }
                        }

                        SlideLivePreviewCanvas(
                            previewState = previewState,
                            simulatedZone = simulatedZone,
                        )
                    } else {
                        SwitcherSwitchRow(
                            label = stringResource(R.string.switcher_preview_slidebar_expanded),
                            checked = slidebarExpandedPreview,
                            onCheckedChange = { slidebarExpandedPreview = it },
                        )
                        SlidebarLivePreviewBox(
                            previewState = previewState,
                            expanded = slidebarExpandedPreview,
                        )
                    }
                }
            }
        }

        // 2. Slide Presets, Opacity, Quick Flip, Live Switching
        item {
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Text(
                        text = stringResource(R.string.switcher_preset_section),
                        style = MaterialTheme.typography.titleMedium,
                    )
                    SingleChoiceSegmentedButtonRow(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(IntrinsicSize.Max),
                    ) {
                        val presets = listOf(
                            SlideVisualPreset.MATERIAL_YOU_TONAL to stringResource(R.string.switcher_preset_tonal),
                            SlideVisualPreset.FROSTED_GLASS to stringResource(R.string.switcher_preset_frosted),
                            SlideVisualPreset.PURE_ICON to stringResource(R.string.switcher_preset_pure),
                        )
                        presets.forEachIndexed { idx, (preset, label) ->
                            SegmentedButton(
                                selected = effectiveConfig.slidePreset == preset,
                                onClick = {
                                    commitDiscrete { it.copy(slidePreset = preset) }
                                },
                                shape = SegmentedButtonDefaults.itemShape(index = idx, count = presets.size),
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

                    val opacityPct = (effectiveConfig.overlayOpacity * 100f).roundToInt()
                    Text(
                        text = stringResource(R.string.switcher_slider_opacity, opacityPct),
                        style = MaterialTheme.typography.bodyMedium,
                    )
                    Slider(
                        value = effectiveConfig.overlayOpacity,
                        onValueChange = { alpha ->
                            if (!alpha.isFinite()) return@Slider
                            val clamped = alpha.coerceIn(
                                SwitcherConfig.MIN_OVERLAY_OPACITY,
                                SwitcherConfig.MAX_OVERLAY_OPACITY,
                            )
                            updateDraft { live -> live.copy(overlayOpacity = clamped) }
                        },
                        onValueChangeFinished = {
                            commitActiveDraft()
                        },
                        valueRange = SwitcherConfig.MIN_OVERLAY_OPACITY..SwitcherConfig.MAX_OVERLAY_OPACITY,
                    )

                    SwitcherSwitchRow(
                        label = stringResource(R.string.switcher_toggle_quick_flip),
                        checked = effectiveConfig.quickFlipEnabled,
                        onCheckedChange = { enabled ->
                            commitDiscrete { it.copy(quickFlipEnabled = enabled) }
                        },
                    )
                    SwitcherSwitchRow(
                        label = stringResource(R.string.switcher_toggle_live_switching),
                        checked = effectiveConfig.liveSwitchingEnabled,
                        onCheckedChange = { enabled ->
                            commitDiscrete { it.copy(liveSwitchingEnabled = enabled) }
                        },
                    )

                    HorizontalDivider()

                    Text(
                        text = stringResource(R.string.switcher_slide_scale_section),
                        style = MaterialTheme.typography.titleSmall,
                    )

                    val slideCardPct = (effectiveConfig.slideCardScale * 100f).roundToInt()
                    Text(
                        text = stringResource(R.string.switcher_slider_slide_card_scale, slideCardPct),
                        style = MaterialTheme.typography.bodyMedium,
                    )
                    Slider(
                        value = effectiveConfig.slideCardScale,
                        onValueChange = { scale ->
                            if (!scale.isFinite()) return@Slider
                            val clamped = scale.coerceIn(
                                SwitcherConfig.MIN_SLIDE_CARD_SCALE,
                                SwitcherConfig.MAX_SLIDE_CARD_SCALE,
                            )
                            updateDraft { live -> live.copy(slideCardScale = clamped) }
                        },
                        onValueChangeFinished = { commitActiveDraft() },
                        valueRange = SwitcherConfig.MIN_SLIDE_CARD_SCALE..SwitcherConfig.MAX_SLIDE_CARD_SCALE,
                    )

                    val slideIconPct = (effectiveConfig.slideIconScale * 100f).roundToInt()
                    Text(
                        text = stringResource(R.string.switcher_slider_slide_icon_scale, slideIconPct),
                        style = MaterialTheme.typography.bodyMedium,
                    )
                    Slider(
                        value = effectiveConfig.slideIconScale,
                        onValueChange = { scale ->
                            if (!scale.isFinite()) return@Slider
                            val clamped = scale.coerceIn(
                                SwitcherConfig.MIN_SLIDE_ICON_SCALE,
                                SwitcherConfig.MAX_SLIDE_ICON_SCALE,
                            )
                            updateDraft { live -> live.copy(slideIconScale = clamped) }
                        },
                        onValueChangeFinished = { commitActiveDraft() },
                        valueRange = SwitcherConfig.MIN_SLIDE_ICON_SCALE..SwitcherConfig.MAX_SLIDE_ICON_SCALE,
                    )

                    val slideTextPct = (effectiveConfig.slideTextScale * 100f).roundToInt()
                    Text(
                        text = stringResource(R.string.switcher_slider_slide_text_scale, slideTextPct),
                        style = MaterialTheme.typography.bodyMedium,
                    )
                    Slider(
                        value = effectiveConfig.slideTextScale,
                        onValueChange = { scale ->
                            if (!scale.isFinite()) return@Slider
                            val clamped = scale.coerceIn(
                                SwitcherConfig.MIN_SLIDE_TEXT_SCALE,
                                SwitcherConfig.MAX_SLIDE_TEXT_SCALE,
                            )
                            updateDraft { live -> live.copy(slideTextScale = clamped) }
                        },
                        onValueChangeFinished = { commitActiveDraft() },
                        valueRange = SwitcherConfig.MIN_SLIDE_TEXT_SCALE..SwitcherConfig.MAX_SLIDE_TEXT_SCALE,
                    )

                    HorizontalDivider()

                    Text(
                        text = stringResource(R.string.switcher_launch_transition_section),
                        style = MaterialTheme.typography.titleSmall,
                    )
                    val transitionOptions = listOf(
                        AppLaunchTransitionMode.SYSTEM_DEFAULT to
                            stringResource(R.string.switcher_transition_system_default),
                        AppLaunchTransitionMode.INSTANT_NONE to
                            stringResource(R.string.switcher_transition_instant_none),
                    )
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        transitionOptions.forEach { (mode, label) ->
                            FilterChip(
                                selected = effectiveConfig.appLaunchTransitionMode == mode,
                                onClick = {
                                    commitDiscrete { it.copy(appLaunchTransitionMode = mode) }
                                },
                                label = { Text(label) },
                            )
                        }
                    }
                    Text(
                        text = stringResource(R.string.switcher_launch_transition_wmshell_note),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }

        // 3. Directional Actions (Swipe Up, Swipe Down, Fixed Opposite Close)
        item {
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Text(
                        text = stringResource(R.string.switcher_swipe_up_section),
                        style = MaterialTheme.typography.titleMedium,
                    )
                    VerticalActionChips(
                        selected = effectiveConfig.swipeUpAction,
                        onSelect = { action ->
                            commitDiscrete { it.copy(swipeUpAction = action) }
                        },
                    )
                    val swipeUpThresholdInt = effectiveConfig.swipeUpThresholdDp.roundToInt()
                    Text(
                        text = stringResource(R.string.switcher_slider_swipe_up_threshold, swipeUpThresholdInt),
                        style = MaterialTheme.typography.bodyMedium,
                    )
                    Slider(
                        value = effectiveConfig.swipeUpThresholdDp,
                        onValueChange = { thresholdDp ->
                            if (!thresholdDp.isFinite()) return@Slider
                            val clamped = thresholdDp.coerceIn(
                                SwitcherConfig.MIN_SWIPE_UP_THRESHOLD_DP,
                                SwitcherConfig.MAX_SWIPE_UP_THRESHOLD_DP,
                            )
                            updateDraft { live -> live.copy(swipeUpThresholdDp = clamped) }
                        },
                        onValueChangeFinished = { commitActiveDraft() },
                        valueRange = SwitcherConfig.MIN_SWIPE_UP_THRESHOLD_DP..SwitcherConfig.MAX_SWIPE_UP_THRESHOLD_DP,
                    )

                    HorizontalDivider()

                    Text(
                        text = stringResource(R.string.switcher_swipe_down_section),
                        style = MaterialTheme.typography.titleMedium,
                    )
                    VerticalActionChips(
                        selected = effectiveConfig.swipeDownAction,
                        onSelect = { action ->
                            commitDiscrete { it.copy(swipeDownAction = action) }
                        },
                    )
                    val swipeDownThresholdInt = effectiveConfig.swipeDownThresholdDp.roundToInt()
                    Text(
                        text = stringResource(R.string.switcher_slider_swipe_down_threshold, swipeDownThresholdInt),
                        style = MaterialTheme.typography.bodyMedium,
                    )
                    Slider(
                        value = effectiveConfig.swipeDownThresholdDp,
                        onValueChange = { thresholdDp ->
                            if (!thresholdDp.isFinite()) return@Slider
                            val clamped = thresholdDp.coerceIn(
                                SwitcherConfig.MIN_SWIPE_DOWN_THRESHOLD_DP,
                                SwitcherConfig.MAX_SWIPE_DOWN_THRESHOLD_DP,
                            )
                            updateDraft { live -> live.copy(swipeDownThresholdDp = clamped) }
                        },
                        onValueChangeFinished = { commitActiveDraft() },
                        valueRange = SwitcherConfig.MIN_SWIPE_DOWN_THRESHOLD_DP..SwitcherConfig.MAX_SWIPE_DOWN_THRESHOLD_DP,
                    )

                    HorizontalDivider()

                    Text(
                        text = stringResource(R.string.switcher_diagonal_down_section),
                        style = MaterialTheme.typography.titleMedium,
                    )
                    SwitcherSwitchRow(
                        label = stringResource(R.string.switcher_diagonal_down_toggle),
                        checked = effectiveConfig.diagonalDownAction == EdgeDiagonalAction.BACK,
                        onCheckedChange = { enabled ->
                            commitDiscrete {
                                it.copy(
                                    diagonalDownAction = if (enabled) {
                                        EdgeDiagonalAction.BACK
                                    } else {
                                        EdgeDiagonalAction.NONE
                                    },
                                )
                            }
                        },
                    )
                    Text(
                        text = stringResource(R.string.switcher_diagonal_down_hint),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )

                    if (effectiveConfig.isDiagonalDownBackEnabled) {
                        val minAngleInt = effectiveConfig.diagonalMinAngleDeg.roundToInt()
                        Text(
                            text = stringResource(R.string.switcher_diagonal_angle_label, minAngleInt),
                            style = MaterialTheme.typography.bodyMedium,
                        )
                        val anglePresets = listOf(
                            30f to stringResource(R.string.switcher_diagonal_angle_wide),
                            36f to stringResource(R.string.switcher_diagonal_angle_balanced),
                            45f to stringResource(R.string.switcher_diagonal_angle_strict),
                        )
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            anglePresets.forEach { (deg, label) ->
                                FilterChip(
                                    selected = abs(effectiveConfig.diagonalMinAngleDeg - deg) < 0.5f,
                                    onClick = {
                                        commitDiscrete { it.copy(diagonalMinAngleDeg = deg) }
                                    },
                                    label = { Text(label) },
                                )
                            }
                        }
                        Slider(
                            value = effectiveConfig.diagonalMinAngleDeg,
                            onValueChange = { deg ->
                                if (!deg.isFinite()) return@Slider
                                val clamped = deg.coerceIn(
                                    SwitcherConfig.MIN_DIAGONAL_MIN_ANGLE_DEG,
                                    SwitcherConfig.MAX_DIAGONAL_MIN_ANGLE_DEG,
                                )
                                updateDraft { live -> live.copy(diagonalMinAngleDeg = clamped) }
                            },
                            onValueChangeFinished = { commitActiveDraft() },
                            valueRange = SwitcherConfig.MIN_DIAGONAL_MIN_ANGLE_DEG..
                                SwitcherConfig.MAX_DIAGONAL_MIN_ANGLE_DEG,
                        )

                        val diagDistInt = effectiveConfig.diagonalBackCommitDistanceDp.roundToInt()
                        Text(
                            text = stringResource(R.string.switcher_diagonal_distance_label, diagDistInt),
                            style = MaterialTheme.typography.bodyMedium,
                        )
                        val distancePresets = listOf(
                            36f to stringResource(R.string.switcher_diagonal_distance_short),
                            48f to stringResource(R.string.switcher_diagonal_distance_standard),
                            64f to stringResource(R.string.switcher_diagonal_distance_long),
                        )
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            distancePresets.forEach { (distDp, label) ->
                                FilterChip(
                                    selected = abs(effectiveConfig.diagonalBackCommitDistanceDp - distDp) < 0.5f,
                                    onClick = {
                                        commitDiscrete { it.copy(diagonalBackCommitDistanceDp = distDp) }
                                    },
                                    label = { Text(label) },
                                )
                            }
                        }
                        Slider(
                            value = effectiveConfig.diagonalBackCommitDistanceDp,
                            onValueChange = { distDp ->
                                if (!distDp.isFinite()) return@Slider
                                val clamped = distDp.coerceIn(
                                    SwitcherConfig.MIN_DIAGONAL_COMMIT_DISTANCE_DP,
                                    SwitcherConfig.MAX_DIAGONAL_COMMIT_DISTANCE_DP,
                                )
                                updateDraft { live -> live.copy(diagonalBackCommitDistanceDp = clamped) }
                            },
                            onValueChangeFinished = { commitActiveDraft() },
                            valueRange = SwitcherConfig.MIN_DIAGONAL_COMMIT_DISTANCE_DP..
                                SwitcherConfig.MAX_DIAGONAL_COMMIT_DISTANCE_DP,
                        )

                        SwitcherSwitchRow(
                            label = stringResource(R.string.switcher_diagonal_apply_slidebar_edge_toggle),
                            checked = effectiveConfig.diagonalGestureApplyOnSlidebarEdge,
                            onCheckedChange = { enabled ->
                                commitDiscrete { it.copy(diagonalGestureApplyOnSlidebarEdge = enabled) }
                            },
                        )
                        Text(
                            text = stringResource(R.string.switcher_diagonal_apply_slidebar_edge_hint),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }

                    HorizontalDivider()

                    Text(
                        text = stringResource(R.string.switcher_opposite_close_title),
                        style = MaterialTheme.typography.titleSmall,
                    )
                    Text(
                        text = stringResource(R.string.switcher_opposite_close_fixed),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    AssistChip(
                        onClick = {},
                        leadingIcon = {
                            val icon = if (privilegedCapability is PrivilegedCapabilityState.ShizukuReady) {
                                SwitchrIcons.CheckCircle
                            } else {
                                SwitchrIcons.Warning
                            }
                            Icon(imageVector = icon, contentDescription = null)
                        },
                        label = {
                            Text(
                                when (privilegedCapability) {
                                    is PrivilegedCapabilityState.StandardOnly ->
                                        stringResource(R.string.switcher_capability_standard)
                                    is PrivilegedCapabilityState.ShizukuReady ->
                                        stringResource(R.string.switcher_capability_shizuku)
                                    is PrivilegedCapabilityState.Degraded ->
                                        stringResource(
                                            R.string.switcher_capability_degraded,
                                            privilegedCapability.reason,
                                        )
                                },
                            )
                        },
                    )
                }
            }
        }

        // 4. Slidebar Settings (Dwell, 1D, 2A, 2B)
        item {
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Text(
                        text = stringResource(R.string.switcher_slidebar_section),
                        style = MaterialTheme.typography.titleMedium,
                    )
                    Text(
                        text = stringResource(R.string.switcher_slider_dwell_ms, effectiveConfig.slidebarDwellMs),
                        style = MaterialTheme.typography.bodyMedium,
                    )
                    Slider(
                        value = effectiveConfig.slidebarDwellMs.toFloat(),
                        onValueChange = { msVal ->
                            if (!msVal.isFinite()) return@Slider
                            val rounded = msVal.roundToInt().toLong().coerceIn(
                                SwitcherConfig.MIN_SLIDEBAR_DWELL_MS,
                                SwitcherConfig.MAX_SLIDEBAR_DWELL_MS,
                            )
                            updateDraft { live -> live.copy(slidebarDwellMs = rounded) }
                        },
                        onValueChangeFinished = {
                            commitActiveDraft()
                        },
                        valueRange = SwitcherConfig.MIN_SLIDEBAR_DWELL_MS.toFloat()..
                            SwitcherConfig.MAX_SLIDEBAR_DWELL_MS.toFloat(),
                    )

                    SwitcherSwitchRow(
                        label = stringResource(R.string.switcher_toggle_slidebar_open_expanded),
                        checked = effectiveConfig.slidebarOpenDirectlyExpanded,
                        onCheckedChange = { enabled ->
                            if (enabled) {
                                slidebarExpandedPreview = true
                            }
                            commitDiscrete { it.copy(slidebarOpenDirectlyExpanded = enabled) }
                        },
                    )
                    Text(
                        text = stringResource(R.string.switcher_slidebar_open_expanded_hint),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    SwitcherSwitchRow(
                        label = stringResource(R.string.switcher_toggle_home_button),
                        checked = effectiveConfig.slidebarHomeButtonEnabled,
                        onCheckedChange = { enabled ->
                            commitDiscrete { it.copy(slidebarHomeButtonEnabled = enabled) }
                        },
                    )
                    SwitcherSwitchRow(
                        label = stringResource(R.string.switcher_toggle_thumb_anchor),
                        checked = effectiveConfig.thumbAnchorEnabled,
                        onCheckedChange = { enabled ->
                            commitDiscrete { it.copy(thumbAnchorEnabled = enabled) }
                        },
                    )
                    SwitcherSwitchRow(
                        label = stringResource(R.string.switcher_toggle_bottom_up),
                        checked = effectiveConfig.bottomUpOrder,
                        onCheckedChange = { enabled ->
                            commitDiscrete { it.copy(bottomUpOrder = enabled) }
                        },
                    )
                    SwitcherSwitchRow(
                        label = stringResource(R.string.switcher_toggle_transition_anim),
                        checked = effectiveConfig.slidebarTransitionAnimationEnabled,
                        onCheckedChange = { enabled ->
                            commitDiscrete {
                                it.copy(slidebarTransitionAnimationEnabled = enabled)
                            }
                        },
                    )
                    SwitcherSwitchRow(
                        label = stringResource(R.string.switcher_toggle_dynamic_accent),
                        checked = effectiveConfig.dynamicAppAccentEnabled,
                        onCheckedChange = { enabled ->
                            commitDiscrete { it.copy(dynamicAppAccentEnabled = enabled) }
                        },
                    )
                    SwitcherSwitchRow(
                        label = stringResource(R.string.switcher_quick_search_toggle),
                        checked = effectiveConfig.slidebarQuickSearchEnabled,
                        onCheckedChange = { enabled ->
                            commitDiscrete { it.copy(slidebarQuickSearchEnabled = enabled) }
                        },
                    )
                    Text(
                        text = stringResource(R.string.switcher_quick_search_hint),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )

                    HorizontalDivider()

                    SwitcherSwitchRow(
                        label = stringResource(R.string.switcher_badges_toggle),
                        checked = effectiveConfig.notificationBadgesEnabled,
                        onCheckedChange = { enabled ->
                            commitDiscrete { it.copy(notificationBadgesEnabled = enabled) }
                        },
                    )
                    Text(
                        text = stringResource(R.string.switcher_badges_hint),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        AssistChip(
                            onClick = onOpenNotificationListenerSettings,
                            label = {
                                Text(
                                    text = stringResource(
                                        if (notificationListenerGranted) {
                                            R.string.switcher_badges_perm_granted
                                        } else {
                                            R.string.switcher_badges_perm_missing
                                        },
                                    ),
                                )
                            },
                        )
                        if (!notificationListenerGranted) {
                            OutlinedButton(onClick = onOpenNotificationListenerSettings) {
                                Text(stringResource(R.string.switcher_badges_grant_btn))
                            }
                        }
                    }

                    HorizontalDivider()

                    val barWidthPct = (effectiveConfig.slidebarWidthScale * 100f).roundToInt()
                    Text(
                        text = stringResource(R.string.switcher_slider_slidebar_width_scale, barWidthPct),
                        style = MaterialTheme.typography.bodyMedium,
                    )
                    Slider(
                        value = effectiveConfig.slidebarWidthScale,
                        onValueChange = { scale ->
                            if (!scale.isFinite()) return@Slider
                            val clamped = scale.coerceIn(
                                SwitcherConfig.MIN_SLIDEBAR_WIDTH_SCALE,
                                SwitcherConfig.MAX_SLIDEBAR_WIDTH_SCALE,
                            )
                            updateDraft { live -> live.copy(slidebarWidthScale = clamped) }
                        },
                        onValueChangeFinished = { commitActiveDraft() },
                        valueRange = SwitcherConfig.MIN_SLIDEBAR_WIDTH_SCALE..SwitcherConfig.MAX_SLIDEBAR_WIDTH_SCALE,
                    )

                    val barMaxHeightPct = (effectiveConfig.slidebarMaxHeightFraction * 100f).roundToInt()
                    Text(
                        text = stringResource(R.string.switcher_slider_slidebar_max_height_pct, barMaxHeightPct),
                        style = MaterialTheme.typography.bodyMedium,
                    )
                    Slider(
                        value = effectiveConfig.slidebarMaxHeightFraction,
                        onValueChange = { frac ->
                            if (!frac.isFinite()) return@Slider
                            val clamped = frac.coerceIn(
                                SwitcherConfig.MIN_SLIDEBAR_MAX_HEIGHT_FRACTION,
                                SwitcherConfig.MAX_SLIDEBAR_MAX_HEIGHT_FRACTION,
                            )
                            updateDraft { live -> live.copy(slidebarMaxHeightFraction = clamped) }
                        },
                        onValueChangeFinished = { commitActiveDraft() },
                        valueRange = SwitcherConfig.MIN_SLIDEBAR_MAX_HEIGHT_FRACTION..
                            SwitcherConfig.MAX_SLIDEBAR_MAX_HEIGHT_FRACTION,
                    )

                    val barItemPct = (effectiveConfig.slidebarItemScale * 100f).roundToInt()
                    Text(
                        text = stringResource(R.string.switcher_slider_slidebar_item_scale, barItemPct),
                        style = MaterialTheme.typography.bodyMedium,
                    )
                    Slider(
                        value = effectiveConfig.slidebarItemScale,
                        onValueChange = { scale ->
                            if (!scale.isFinite()) return@Slider
                            val clamped = scale.coerceIn(
                                SwitcherConfig.MIN_SLIDEBAR_ITEM_SCALE,
                                SwitcherConfig.MAX_SLIDEBAR_ITEM_SCALE,
                            )
                            updateDraft { live -> live.copy(slidebarItemScale = clamped) }
                        },
                        onValueChangeFinished = { commitActiveDraft() },
                        valueRange = SwitcherConfig.MIN_SLIDEBAR_ITEM_SCALE..SwitcherConfig.MAX_SLIDEBAR_ITEM_SCALE,
                    )

                    val barTextPct = (effectiveConfig.slidebarTextScale * 100f).roundToInt()
                    Text(
                        text = stringResource(R.string.switcher_slider_slidebar_text_scale, barTextPct),
                        style = MaterialTheme.typography.bodyMedium,
                    )
                    Slider(
                        value = effectiveConfig.slidebarTextScale,
                        onValueChange = { scale ->
                            if (!scale.isFinite()) return@Slider
                            val clamped = scale.coerceIn(
                                SwitcherConfig.MIN_SLIDEBAR_TEXT_SCALE,
                                SwitcherConfig.MAX_SLIDEBAR_TEXT_SCALE,
                            )
                            updateDraft { live -> live.copy(slidebarTextScale = clamped) }
                        },
                        onValueChangeFinished = { commitActiveDraft() },
                        valueRange = SwitcherConfig.MIN_SLIDEBAR_TEXT_SCALE..SwitcherConfig.MAX_SLIDEBAR_TEXT_SCALE,
                    )
                }
            }
        }

        item {
            OutlinedButton(
                onClick = {
                    cancelDraftAndRestorePreview()
                    onResetSwitcher()
                },
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(stringResource(R.string.switcher_reset_btn))
            }
            Spacer(modifier = Modifier.height(8.dp))
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun VerticalActionChips(
    selected: SlideVerticalAction,
    onSelect: (SlideVerticalAction) -> Unit,
) {
    val actions = listOf(
        SlideVerticalAction.NONE to stringResource(R.string.switcher_action_none),
        SlideVerticalAction.CANCEL to stringResource(R.string.switcher_action_cancel),
        SlideVerticalAction.HOME to stringResource(R.string.switcher_action_home),
        SlideVerticalAction.BACK to stringResource(R.string.switcher_action_back),
        SlideVerticalAction.RECENTS to stringResource(R.string.switcher_action_recents),
        SlideVerticalAction.OPEN_SLIDEBAR to stringResource(R.string.switcher_action_slidebar),
        SlideVerticalAction.LOCK_SCREEN to stringResource(R.string.switcher_action_lock),
    )
    FlowRow(
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        actions.forEach { (action, label) ->
            FilterChip(
                selected = selected == action,
                onClick = { onSelect(action) },
                label = { Text(label) },
            )
        }
    }
}

@Composable
private fun SlideLivePreviewCanvas(
    previewState: SwitcherLivePreviewModel.LivePreviewState,
    simulatedZone: SlidePreviewZone,
) {
    val previewItem = previewState.activeSlidePreviewItem
    val rawAccentArgb = previewItem?.accentColorArgb
    val effectiveAccent = if (previewState.useDynamicAccent && rawAccentArgb != null) {
        Color(rawAccentArgb)
    } else {
        MaterialTheme.colorScheme.primary
    }

    val upLabel = actionDisplayLabel(previewState.upAction)
    val downLabel = actionDisplayLabel(previewState.downAction)

    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .height(220.dp),
        shape = RoundedCornerShape(18.dp),
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
    ) {
        Column(modifier = Modifier.fillMaxSize()) {
            // Top 1/3 band
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f)
                    .background(
                        if (simulatedZone == SlidePreviewZone.TOP_UP) {
                            MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.7f)
                        } else {
                            Color.Transparent
                        },
                    )
                    .padding(horizontal = 12.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = "${
                        stringResource(
                            R.string.switcher_preview_sim_up,
                            previewState.swipeUpThresholdDp.roundToInt(),
                        )
                    }: $upLabel",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            // Center neutral band + card
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1.4f),
                contentAlignment = Alignment.Center,
            ) {
                val isClosing = simulatedZone == SlidePreviewZone.OPPOSITE_CLOSE
                val cardBg = when {
                    isClosing -> MaterialTheme.colorScheme.errorContainer
                    previewState.preset == SlideVisualPreset.MATERIAL_YOU_TONAL ->
                        MaterialTheme.colorScheme.surfaceContainerHigh
                    previewState.preset == SlideVisualPreset.FROSTED_GLASS ->
                        MaterialTheme.colorScheme.surface.copy(alpha = 0.72f)
                    else -> Color.Transparent
                }
                val borderStroke = when {
                    isClosing -> BorderStroke(1.5.dp, MaterialTheme.colorScheme.error)
                    previewState.preset == SlideVisualPreset.FROSTED_GLASS ->
                        BorderStroke(1.dp, Color.White.copy(alpha = 0.45f))
                    previewState.preset == SlideVisualPreset.MATERIAL_YOU_TONAL ->
                        BorderStroke(1.dp, effectiveAccent.copy(alpha = 0.45f))
                    else -> null
                }

                val cardW = (116f * previewState.slideCardScale).coerceIn(78f, 164f).dp
                val cardH = (100f * previewState.slideCardScale).coerceIn(72f, 134f).dp
                val circleSize = (38f * previewState.slideCardScale * previewState.slideIconScale)
                    .coerceIn(22f, 54f).dp
                val titleFontSp = (12f * previewState.slideCardScale * previewState.slideTextScale)
                    .coerceIn(9f, 18f).sp
                Surface(
                    modifier = Modifier
                        .width(cardW)
                        .height(cardH)
                        .alpha(previewState.overlayOpacity),
                    shape = RoundedCornerShape(20.dp),
                    color = cardBg,
                    border = borderStroke,
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxSize()
                            .padding(8.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.Center,
                    ) {
                        Box(
                            modifier = Modifier
                                .size(circleSize)
                                .clip(CircleShape)
                                .background(
                                    if (isClosing) {
                                        MaterialTheme.colorScheme.error
                                    } else {
                                        effectiveAccent
                                    },
                                ),
                            contentAlignment = Alignment.Center,
                        ) {
                            if (isClosing) {
                                Icon(
                                    imageVector = SwitchrIcons.Close,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.onError,
                                    modifier = Modifier.size((20f * previewState.slideIconScale).coerceIn(14f, 28f).dp),
                                )
                            } else {
                                Text(
                                    text = (previewItem?.label?.take(1) ?: "S").uppercase(),
                                    color = Color.White,
                                    fontWeight = FontWeight.Bold,
                                    fontSize = titleFontSp,
                                )
                            }
                        }
                        Spacer(modifier = Modifier.height(6.dp))
                        Text(
                            text = if (isClosing) {
                                "CLOSE_APP"
                            } else {
                                previewItem?.label ?: "Switchr"
                            },
                            style = MaterialTheme.typography.labelMedium,
                            fontSize = titleFontSp,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            color = if (isClosing) {
                                MaterialTheme.colorScheme.onErrorContainer
                            } else {
                                MaterialTheme.colorScheme.onSurface
                            },
                        )
                    }
                }
            }

            // Bottom swipe band
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(0.6f)
                    .background(
                        if (simulatedZone == SlidePreviewZone.BOTTOM_DOWN) {
                            MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.7f)
                        } else {
                            Color.Transparent
                        },
                    )
                    .padding(horizontal = 12.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = "${
                        stringResource(
                            R.string.switcher_preview_sim_down,
                            previewState.swipeDownThresholdDp.roundToInt(),
                        )
                    }: $downLabel",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

@Composable
private fun SlidebarLivePreviewBox(
    previewState: SwitcherLivePreviewModel.LivePreviewState,
    expanded: Boolean,
) {
    val mruSubset = previewState.visibleSlidebarMruWindow
    val highlightedIdx = previewState.highlightedVisibleMruIndex

    Box(
        modifier = Modifier.fillMaxWidth(),
        contentAlignment = Alignment.Center,
    ) {
        val barW = if (expanded) {
            (216f * previewState.slidebarWidthScale).coerceIn(140f, 302f).dp
        } else {
            (76f * previewState.slidebarWidthScale).coerceIn(56f, 108f).dp
        }
        Surface(
            modifier = Modifier
                .width(barW)
                .animateContentSize()
                .alpha(previewState.overlayOpacity),
            shape = RoundedCornerShape(24.dp),
            color = MaterialTheme.colorScheme.surfaceContainerHigh,
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        ) {
            Column(
                modifier = Modifier.padding(vertical = 8.dp, horizontal = 8.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                // Section A: Fixed pinned header
                val pinnedShown = previewState.pinnedPreviewItems.take(2)
                if (pinnedShown.isNotEmpty()) {
                    pinnedShown.forEach { item ->
                        SlidebarPreviewRow(
                            label = item.label,
                            accentArgb = item.accentColorArgb,
                            useDynamicAccent = previewState.useDynamicAccent,
                            highlighted = false,
                            expanded = expanded,
                            itemScale = previewState.slidebarItemScale,
                            textScale = previewState.slidebarTextScale,
                        )
                    }
                    HorizontalDivider()
                }

                // Section B: Finite MRU viewport
                mruSubset.forEachIndexed { idx, item ->
                    SlidebarPreviewRow(
                        label = item.label,
                        accentArgb = item.accentColorArgb,
                        useDynamicAccent = previewState.useDynamicAccent,
                        highlighted = idx == highlightedIdx,
                        expanded = expanded,
                        itemScale = previewState.slidebarItemScale,
                        textScale = previewState.slidebarTextScale,
                    )
                }

                // Section C: Optional fixed Home footer
                if (previewState.slidebarHomeVisible) {
                    HorizontalDivider()
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(14.dp))
                            .background(MaterialTheme.colorScheme.surfaceContainerHighest)
                            .padding(horizontal = 8.dp, vertical = (6f * previewState.slidebarItemScale).dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = if (expanded) Arrangement.Start else Arrangement.Center,
                    ) {
                        Icon(
                            imageVector = SwitchrIcons.Home,
                            contentDescription = null,
                            modifier = Modifier.size((18f * previewState.slidebarItemScale).coerceIn(13f, 26f).dp),
                            tint = MaterialTheme.colorScheme.primary,
                        )
                        if (expanded) {
                            Spacer(modifier = Modifier.width(8.dp))
                            Text(
                                text = stringResource(R.string.switcher_action_home),
                                style = MaterialTheme.typography.labelMedium,
                                fontSize = (12f * previewState.slidebarTextScale).coerceIn(9f, 17f).sp,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun SlidebarPreviewRow(
    label: String,
    accentArgb: Int?,
    useDynamicAccent: Boolean,
    highlighted: Boolean,
    expanded: Boolean,
    itemScale: Float,
    textScale: Float,
) {
    val dotColor = if (useDynamicAccent && accentArgb != null) {
        Color(accentArgb)
    } else {
        MaterialTheme.colorScheme.primary
    }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .background(
                if (highlighted) {
                    dotColor.copy(alpha = 0.22f)
                } else {
                    Color.Transparent
                },
            )
            .padding(horizontal = 6.dp, vertical = (4f * itemScale).dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = if (expanded) Arrangement.Start else Arrangement.Center,
    ) {
        Box(
            modifier = Modifier
                .size(((if (highlighted) 26f else 22f) * itemScale).coerceIn(16f, 36f).dp)
                .clip(CircleShape)
                .background(dotColor),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                text = label.take(1).uppercase(),
                style = MaterialTheme.typography.labelSmall,
                color = Color.White,
                fontWeight = FontWeight.Bold,
            )
        }
        if (expanded) {
            Spacer(modifier = Modifier.width(8.dp))
            Text(
                text = label,
                style = MaterialTheme.typography.labelMedium,
                fontSize = (12f * textScale).coerceIn(9f, 17f).sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                fontWeight = if (highlighted) FontWeight.SemiBold else FontWeight.Normal,
            )
        }
    }
}

@Composable
private fun actionDisplayLabel(action: SlideVerticalAction): String = when (action) {
    SlideVerticalAction.NONE -> stringResource(R.string.switcher_action_none)
    SlideVerticalAction.CANCEL -> stringResource(R.string.switcher_action_cancel)
    SlideVerticalAction.HOME -> stringResource(R.string.switcher_action_home)
    SlideVerticalAction.BACK -> stringResource(R.string.switcher_action_back)
    SlideVerticalAction.RECENTS -> stringResource(R.string.switcher_action_recents)
    SlideVerticalAction.OPEN_SLIDEBAR -> stringResource(R.string.switcher_action_slidebar)
    SlideVerticalAction.LOCK_SCREEN -> stringResource(R.string.switcher_action_lock)
}

@Composable
private fun SwitcherSwitchRow(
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
