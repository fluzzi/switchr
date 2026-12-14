package com.switchr.app.ui

import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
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
import com.switchr.app.R
import com.switchr.app.mru.MruRuntimeSnapshot
import com.switchr.app.privileged.PrivilegedCapabilityState
import com.switchr.app.render.SlideVerticalAction
import com.switchr.app.render.SlideVisualPreset
import com.switchr.app.render.SwitcherConfig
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
                    SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
                        SegmentedButton(
                            selected = previewSurface == SwitcherPreviewSurface.SLIDE,
                            onClick = { previewSurface = SwitcherPreviewSurface.SLIDE },
                            shape = SegmentedButtonDefaults.itemShape(index = 0, count = 2),
                        ) {
                            Text(stringResource(R.string.switcher_preview_tab_slide))
                        }
                        SegmentedButton(
                            selected = previewSurface == SwitcherPreviewSurface.SLIDEBAR,
                            onClick = { previewSurface = SwitcherPreviewSurface.SLIDEBAR },
                            shape = SegmentedButtonDefaults.itemShape(index = 1, count = 2),
                        ) {
                            Text(stringResource(R.string.switcher_preview_tab_slidebar))
                        }
                    }

                    if (previewSurface == SwitcherPreviewSurface.SLIDE) {
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            val zoneOptions = listOf(
                                SlidePreviewZone.CENTER to stringResource(R.string.switcher_preview_sim_center),
                                SlidePreviewZone.TOP_UP to stringResource(R.string.switcher_preview_sim_up),
                                SlidePreviewZone.BOTTOM_DOWN to stringResource(R.string.switcher_preview_sim_down),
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
                    SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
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
                            ) {
                                Text(label, maxLines = 1, overflow = TextOverflow.Ellipsis)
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
                    text = "${stringResource(R.string.switcher_preview_sim_up)}: $upLabel",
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

                Surface(
                    modifier = Modifier
                        .width(116.dp)
                        .height(100.dp)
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
                                .size(38.dp)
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
                                    modifier = Modifier.size(20.dp),
                                )
                            } else {
                                Text(
                                    text = (previewItem?.label?.take(1) ?: "S").uppercase(),
                                    color = Color.White,
                                    fontWeight = FontWeight.Bold,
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

            // Bottom 1/5 band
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
                    text = "${stringResource(R.string.switcher_preview_sim_down)}: $downLabel",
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
        Surface(
            modifier = Modifier
                .width(if (expanded) 216.dp else 76.dp)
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
                            .padding(horizontal = 8.dp, vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = if (expanded) Arrangement.Start else Arrangement.Center,
                    ) {
                        Icon(
                            imageVector = SwitchrIcons.Home,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp),
                            tint = MaterialTheme.colorScheme.primary,
                        )
                        if (expanded) {
                            Spacer(modifier = Modifier.width(8.dp))
                            Text(
                                text = stringResource(R.string.switcher_action_home),
                                style = MaterialTheme.typography.labelMedium,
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
            .padding(horizontal = 6.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = if (expanded) Arrangement.Start else Arrangement.Center,
    ) {
        Box(
            modifier = Modifier
                .size(if (highlighted) 26.dp else 22.dp)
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
