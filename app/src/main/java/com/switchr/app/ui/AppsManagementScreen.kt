package com.switchr.app.ui

import android.graphics.Bitmap
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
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
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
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
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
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
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import kotlinx.coroutines.launch
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.switchr.app.R
import com.switchr.app.iconpack.IconPackRepository
import com.switchr.app.model.AppProfileKey
import com.switchr.app.mru.LaunchableAppInfo
import com.switchr.app.mru.MruRuntimeSnapshot
import com.switchr.app.mru.PinnedItemSpec
import com.switchr.app.trigger.EdgeExclusionMode
import com.switchr.app.trigger.PinnedSetBinding
import com.switchr.app.trigger.PinnedSetSlot

private enum class AppsSubTab {
    PINNED,
    EXCLUSIONS_AND_BLACKLIST,
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun AppsManagementScreen(
    mruSnapshot: MruRuntimeSnapshot,
    iconPackRepository: IconPackRepository<Bitmap>,
    iconPackGeneration: Long,
    onPinApp: (PinnedSetSlot, String, String?, Int) -> Unit,
    onUnpinApp: (PinnedSetSlot, PinnedItemSpec) -> Unit,
    onReorderPinnedSlot: (PinnedSetSlot, Int, Int) -> Unit,
    onReplacePinnedSlot: suspend (PinnedSetSlot, List<PinnedItemSpec>) -> Boolean,
    onSetPinnedSetBinding: (PinnedSetBinding) -> Unit,
    onSetBlacklisted: (String, Int, Boolean) -> Unit,
    onSetEdgeExclusion: (String, Int, EdgeExclusionMode) -> Unit,
    onCreateAppPair: (PinnedSetSlot, LaunchableAppInfo, LaunchableAppInfo) -> Unit = { _, _, _ -> },
    modifier: Modifier = Modifier,
) {
    var activeSubTab by remember { mutableStateOf(AppsSubTab.PINNED) }
    var selectedSlot by remember(mruSnapshot.pinnedSetBinding) {
        mutableStateOf(
            if (mruSnapshot.pinnedSetBinding == PinnedSetBinding.SHARED) {
                PinnedSetSlot.SHARED
            } else {
                PinnedSetSlot.LEFT
            },
        )
    }
    var showPinPicker by remember { mutableStateOf(false) }
    var showAppPairDialog by remember { mutableStateOf(false) }
    var exclusionsQuery by remember { mutableStateOf("") }
    var exclusionsFilter by remember { mutableStateOf(ExclusionFilterChip.ALL) }

    val appsByKey = remember(mruSnapshot.launchableApps) {
        mruSnapshot.launchableApps.associateBy { it.profileKey }
    }

    val effectiveSlot = if (mruSnapshot.pinnedSetBinding == PinnedSetBinding.SHARED) {
        PinnedSetSlot.SHARED
    } else if (selectedSlot == PinnedSetSlot.SHARED) {
        PinnedSetSlot.LEFT
    } else {
        selectedSlot
    }

    val authoritativePinned = mruSnapshot.pinnedApps.itemsForSlot(effectiveSlot)
    val reorderController = remember { PinnedReorderController() }
    var displayedPinned by remember { mutableStateOf(authoritativePinned) }
    var draggedIndex by remember { mutableIntStateOf(-1) }
    var slotDuringDrag by remember { mutableStateOf(effectiveSlot) }

    LaunchedEffect(effectiveSlot, authoritativePinned) {
        if (slotDuringDrag != effectiveSlot) {
            displayedPinned = reorderController.cancelOrReconcile(authoritativePinned)
            draggedIndex = -1
            slotDuringDrag = effectiveSlot
        } else {
            displayedPinned = reorderController.reconcileExternalItems(authoritativePinned)
            if (!reorderController.isDragging) {
                draggedIndex = -1
            }
        }
    }

    val exclusionRows = remember(
        mruSnapshot.launchableApps,
        mruSnapshot.blacklistedPackages,
        mruSnapshot.edgeExclusions,
        exclusionsQuery,
        exclusionsFilter,
    ) {
        AppsCatalogFilter.buildExclusionAndBlacklistRows(
            launchableApps = mruSnapshot.launchableApps,
            blacklistedPackages = mruSnapshot.blacklistedPackages,
            edgeExclusions = mruSnapshot.edgeExclusions,
            query = exclusionsQuery,
            filterChip = exclusionsFilter,
        )
    }

    val defaultRowHeightPx = with(LocalDensity.current) { 74.dp.toPx() }
    var measuredRowHeightPx by remember { mutableStateOf(defaultRowHeightPx) }

    val coroutineScope = rememberCoroutineScope()
    val latestAuthoritative by rememberUpdatedState(authoritativePinned)
    val latestReplaceCallback by rememberUpdatedState(onReplacePinnedSlot)

    Column(modifier = modifier.fillMaxSize()) {
        SingleChoiceSegmentedButtonRow(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 12.dp)
                .height(IntrinsicSize.Max),
        ) {
            SegmentedButton(
                selected = activeSubTab == AppsSubTab.PINNED,
                onClick = { activeSubTab = AppsSubTab.PINNED },
                shape = SegmentedButtonDefaults.itemShape(index = 0, count = 2),
                modifier = Modifier.fillMaxHeight(),
            ) {
                Text(
                    text = stringResource(R.string.apps_subtab_pinned),
                    maxLines = 1,
                    softWrap = false,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            SegmentedButton(
                selected = activeSubTab == AppsSubTab.EXCLUSIONS_AND_BLACKLIST,
                onClick = { activeSubTab = AppsSubTab.EXCLUSIONS_AND_BLACKLIST },
                shape = SegmentedButtonDefaults.itemShape(index = 1, count = 2),
                modifier = Modifier.fillMaxHeight(),
            ) {
                Text(
                    text = stringResource(R.string.apps_subtab_exclusions),
                    maxLines = 1,
                    softWrap = false,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }

        if (activeSubTab == AppsSubTab.PINNED) {
            LazyColumn(
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                item {
                    Card(modifier = Modifier.fillMaxWidth()) {
                        Column(
                            modifier = Modifier.padding(16.dp),
                            verticalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            SingleChoiceSegmentedButtonRow(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(IntrinsicSize.Max),
                            ) {
                                SegmentedButton(
                                    selected = mruSnapshot.pinnedSetBinding == PinnedSetBinding.SHARED,
                                    onClick = { onSetPinnedSetBinding(PinnedSetBinding.SHARED) },
                                    shape = SegmentedButtonDefaults.itemShape(index = 0, count = 2),
                                    modifier = Modifier.fillMaxHeight(),
                                ) {
                                    Text(
                                        text = stringResource(R.string.apps_pinned_binding_shared),
                                        maxLines = 1,
                                        softWrap = false,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                                SegmentedButton(
                                    selected = mruSnapshot.pinnedSetBinding == PinnedSetBinding.PER_EDGE,
                                    onClick = { onSetPinnedSetBinding(PinnedSetBinding.PER_EDGE) },
                                    shape = SegmentedButtonDefaults.itemShape(index = 1, count = 2),
                                    modifier = Modifier.fillMaxHeight(),
                                ) {
                                    Text(
                                        text = stringResource(R.string.apps_pinned_binding_per_edge),
                                        maxLines = 1,
                                        softWrap = false,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                            }

                            if (mruSnapshot.pinnedSetBinding == PinnedSetBinding.PER_EDGE) {
                                SingleChoiceSegmentedButtonRow(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .height(IntrinsicSize.Max),
                                ) {
                                    SegmentedButton(
                                        selected = effectiveSlot == PinnedSetSlot.LEFT,
                                        onClick = { selectedSlot = PinnedSetSlot.LEFT },
                                        shape = SegmentedButtonDefaults.itemShape(index = 0, count = 2),
                                        modifier = Modifier.fillMaxHeight(),
                                    ) {
                                        Text(
                                            text = stringResource(R.string.apps_slot_left),
                                            maxLines = 1,
                                            softWrap = false,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                    }
                                    SegmentedButton(
                                        selected = effectiveSlot == PinnedSetSlot.RIGHT,
                                        onClick = { selectedSlot = PinnedSetSlot.RIGHT },
                                        shape = SegmentedButtonDefaults.itemShape(index = 1, count = 2),
                                        modifier = Modifier.fillMaxHeight(),
                                    ) {
                                        Text(
                                            text = stringResource(R.string.apps_slot_right),
                                            maxLines = 1,
                                            softWrap = false,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                    }
                                }
                            }

                            Button(
                                onClick = { showPinPicker = true },
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Icon(
                                    imageVector = SwitchrIcons.Add,
                                    contentDescription = null,
                                    modifier = Modifier.size(18.dp),
                                )
                                Spacer(modifier = Modifier.width(8.dp))
                                Text(stringResource(R.string.apps_btn_pin_app))
                            }

                            OutlinedButton(
                                onClick = { showAppPairDialog = true },
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Icon(
                                    imageVector = SwitchrIcons.Add,
                                    contentDescription = null,
                                    modifier = Modifier.size(18.dp),
                                )
                                Spacer(modifier = Modifier.width(8.dp))
                                Text(stringResource(R.string.apps_pairs_create_btn))
                            }
                            Text(
                                text = stringResource(R.string.apps_pairs_hint),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )

                            if (displayedPinned.isNotEmpty()) {
                                Text(
                                    text = stringResource(R.string.apps_pinned_drag_hint),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                    }
                }

                if (displayedPinned.isEmpty()) {
                    item {
                        Card(modifier = Modifier.fillMaxWidth()) {
                            Text(
                                text = stringResource(R.string.apps_pinned_empty),
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.padding(16.dp),
                            )
                        }
                    }
                } else {
                    item {
                        Column(
                            modifier = Modifier.fillMaxWidth(),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            displayedPinned.forEachIndexed { idx, spec ->
                                val isDragged = idx == draggedIndex
                                val primaryInfo = appsByKey[spec.primaryProfileKey]
                                val secondaryInfo = spec.secondaryProfileKey?.let { appsByKey[it] }
                                val primaryLabel = primaryInfo?.label ?: spec.packageName
                                val rowTitle = if (secondaryInfo != null) {
                                    "$primaryLabel + ${secondaryInfo.label}"
                                } else if (spec.secondaryPackageName != null) {
                                    "$primaryLabel + ${spec.secondaryPackageName}"
                                } else {
                                    primaryLabel
                                }

                                Surface(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .onSizeChanged { coords ->
                                            if (coords.height > 0) {
                                                measuredRowHeightPx = coords.height.toFloat()
                                            }
                                        },
                                    shape = RoundedCornerShape(14.dp),
                                    color = if (isDragged) {
                                        MaterialTheme.colorScheme.primaryContainer
                                    } else {
                                        MaterialTheme.colorScheme.surfaceContainerLow
                                    },
                                    border = if (isDragged) {
                                        BorderStroke(1.5.dp, MaterialTheme.colorScheme.primary)
                                    } else {
                                        BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
                                    },
                                ) {
                                    Row(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .padding(horizontal = 8.dp, vertical = 10.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                    ) {
                                        Box(
                                            modifier = Modifier
                                                .size(40.dp)
                                                .pointerInput(effectiveSlot, idx) {
                                                    detectVerticalDragGestures(
                                                        onDragStart = {
                                                            displayedPinned = reorderController.beginDrag(
                                                                slot = effectiveSlot,
                                                                items = latestAuthoritative,
                                                                index = idx,
                                                            )
                                                            draggedIndex = reorderController.draggedIndex
                                                        },
                                                        onVerticalDrag = { change, dragAmount ->
                                                            change.consume()
                                                            displayedPinned = reorderController.moveDragBy(
                                                                deltaYPx = dragAmount,
                                                                rowHeightPx = measuredRowHeightPx,
                                                            )
                                                            draggedIndex = reorderController.draggedIndex
                                                        },
                                                        onDragEnd = {
                                                            val result = reorderController.finishDrag()
                                                            draggedIndex = -1
                                                            if (result != null) {
                                                                coroutineScope.launch {
                                                                    val committed = latestReplaceCallback(
                                                                        result.first,
                                                                        result.second,
                                                                    )
                                                                    if (!committed) {
                                                                        displayedPinned = reorderController.cancelOrReconcile(
                                                                            latestAuthoritative,
                                                                        )
                                                                    }
                                                                }
                                                            }
                                                        },
                                                        onDragCancel = {
                                                            displayedPinned = reorderController.cancelOrReconcile(
                                                                latestAuthoritative,
                                                            )
                                                            draggedIndex = -1
                                                        },
                                                    )
                                                },
                                            contentAlignment = Alignment.Center,
                                        ) {
                                            Icon(
                                                imageVector = SwitchrIcons.DragHandle,
                                                contentDescription = stringResource(R.string.apps_cd_drag_handle),
                                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                            )
                                        }

                                        AppAsyncIcon(
                                            packageName = spec.packageName,
                                            activityName = spec.activityName ?: primaryInfo?.activityName,
                                            label = primaryLabel,
                                            iconPackRepository = iconPackRepository,
                                            iconPackGeneration = iconPackGeneration,
                                            size = 38.dp,
                                            userId = spec.userId,
                                        )

                                        Spacer(modifier = Modifier.width(10.dp))

                                        Column(modifier = Modifier.weight(1f)) {
                                            Row(
                                                verticalAlignment = Alignment.CenterVertically,
                                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                                            ) {
                                                Text(
                                                    text = rowTitle,
                                                    style = MaterialTheme.typography.bodyMedium,
                                                    fontWeight = FontWeight.Medium,
                                                    maxLines = 1,
                                                    overflow = TextOverflow.Ellipsis,
                                                    modifier = Modifier.weight(1f, fill = false),
                                                )
                                                if (spec.userId != AppProfileKey.PERSONAL_USER_ID || primaryInfo?.isWorkProfile == true) {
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
                                                if (spec.isAppPair) {
                                                    Badge(
                                                        containerColor = MaterialTheme.colorScheme.tertiaryContainer,
                                                        contentColor = MaterialTheme.colorScheme.onTertiaryContainer,
                                                    ) {
                                                        Text(
                                                            text = stringResource(R.string.apps_pinned_pair_badge),
                                                            modifier = Modifier.padding(horizontal = 4.dp),
                                                        )
                                                    }
                                                }
                                            }
                                            Text(
                                                text = if (spec.isAppPair) {
                                                    "${spec.primaryProfileKey.toDiagnosticToken()} + ${
                                                        spec.secondaryProfileKey?.toDiagnosticToken().orEmpty()
                                                    }"
                                                } else {
                                                    spec.primaryProfileKey.toDiagnosticToken()
                                                },
                                                style = MaterialTheme.typography.labelSmall,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis,
                                            )
                                        }

                                        IconButton(
                                            onClick = {
                                                if (idx > 0) {
                                                    onReorderPinnedSlot(effectiveSlot, idx, idx - 1)
                                                }
                                            },
                                            enabled = idx > 0,
                                        ) {
                                            Icon(
                                                imageVector = SwitchrIcons.ArrowUp,
                                                contentDescription = stringResource(R.string.apps_cd_move_up),
                                            )
                                        }
                                        IconButton(
                                            onClick = {
                                                if (idx < displayedPinned.lastIndex) {
                                                    onReorderPinnedSlot(effectiveSlot, idx, idx + 1)
                                                }
                                            },
                                            enabled = idx < displayedPinned.lastIndex,
                                        ) {
                                            Icon(
                                                imageVector = SwitchrIcons.ArrowDown,
                                                contentDescription = stringResource(R.string.apps_cd_move_down),
                                            )
                                        }
                                        IconButton(
                                            onClick = { onUnpinApp(effectiveSlot, spec) },
                                        ) {
                                            Icon(
                                                imageVector = SwitchrIcons.Close,
                                                contentDescription = stringResource(R.string.apps_cd_unpin),
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        } else {
            LazyColumn(
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                item {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedTextField(
                            value = exclusionsQuery,
                            onValueChange = { exclusionsQuery = it },
                            label = { Text(stringResource(R.string.apps_excl_search)) },
                            leadingIcon = {
                                Icon(imageVector = SwitchrIcons.Search, contentDescription = null)
                            },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth(),
                        )

                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            val chips = listOf(
                                ExclusionFilterChip.ALL to stringResource(R.string.apps_filter_all),
                                ExclusionFilterChip.WITH_EXCLUSION_5A to stringResource(R.string.apps_filter_5a),
                                ExclusionFilterChip.BLACKLISTED to stringResource(R.string.apps_filter_blacklisted),
                            )
                            chips.forEach { (chip, label) ->
                                FilterChip(
                                    selected = exclusionsFilter == chip,
                                    onClick = { exclusionsFilter = chip },
                                    label = { Text(label) },
                                )
                            }
                        }
                    }
                }

                if (exclusionRows.isEmpty()) {
                    item {
                        Card(modifier = Modifier.fillMaxWidth()) {
                            Text(
                                text = stringResource(R.string.apps_excl_empty),
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.padding(16.dp),
                            )
                        }
                    }
                } else {
                    items(exclusionRows, key = { it.storageKey }) { row ->
                        val appInfo = appsByKey[row.profileKey]
                        Surface(
                            modifier = Modifier.fillMaxWidth(),
                            shape = RoundedCornerShape(14.dp),
                            color = MaterialTheme.colorScheme.surfaceContainerLow,
                            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                        ) {
                            Column(
                                modifier = Modifier.padding(12.dp),
                                verticalArrangement = Arrangement.spacedBy(10.dp),
                            ) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    AppAsyncIcon(
                                        packageName = row.packageName,
                                        activityName = appInfo?.activityName,
                                        label = row.label,
                                        iconPackRepository = iconPackRepository,
                                        iconPackGeneration = iconPackGeneration,
                                        size = 38.dp,
                                        userId = row.userId,
                                    )
                                    Spacer(modifier = Modifier.width(10.dp))
                                    Column(modifier = Modifier.weight(1f)) {
                                        Row(
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                                        ) {
                                            Text(
                                                text = row.label,
                                                style = MaterialTheme.typography.bodyMedium,
                                                fontWeight = FontWeight.Medium,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis,
                                                modifier = Modifier.weight(1f, fill = false),
                                            )
                                            if (row.isWorkProfile) {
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
                                            if (!row.isInstalled) {
                                                Badge(
                                                    containerColor = MaterialTheme.colorScheme.errorContainer,
                                                    contentColor = MaterialTheme.colorScheme.onErrorContainer,
                                                ) {
                                                    Text(
                                                        text = stringResource(R.string.apps_badge_uninstalled),
                                                        modifier = Modifier.padding(horizontal = 4.dp),
                                                    )
                                                }
                                            }
                                        }
                                        Text(
                                            text = row.profileKey.toDiagnosticToken(),
                                            style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                    }
                                }

                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Text(
                                        text = stringResource(R.string.apps_blacklist_toggle),
                                        style = MaterialTheme.typography.bodySmall,
                                    )
                                    Switch(
                                        checked = row.isBlacklisted,
                                        onCheckedChange = { blocked ->
                                            onSetBlacklisted(row.packageName, row.userId, blocked)
                                        },
                                    )
                                }

                                SingleChoiceSegmentedButtonRow(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .height(IntrinsicSize.Max),
                                ) {
                                    val modes = listOf(
                                        EdgeExclusionMode.NONE to stringResource(R.string.apps_5a_none),
                                        EdgeExclusionMode.LEFT_ONLY to stringResource(R.string.apps_5a_left),
                                        EdgeExclusionMode.RIGHT_ONLY to stringResource(R.string.apps_5a_right),
                                        EdgeExclusionMode.BOTH to stringResource(R.string.apps_5a_both),
                                    )
                                    modes.forEachIndexed { idx, (mode, label) ->
                                        SegmentedButton(
                                            selected = row.edgeExclusion == mode,
                                            onClick = { onSetEdgeExclusion(row.packageName, row.userId, mode) },
                                            shape = SegmentedButtonDefaults.itemShape(
                                                index = idx,
                                                count = modes.size,
                                            ),
                                            modifier = Modifier.fillMaxHeight(),
                                            icon = {},
                                        ) {
                                            Text(
                                                text = label,
                                                style = MaterialTheme.typography.labelSmall,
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
                }
            }
        }
    }

    if (showPinPicker) {
        PinAppPickerDialog(
            slot = effectiveSlot,
            launchableApps = mruSnapshot.launchableApps,
            alreadyPinned = authoritativePinned,
            iconPackRepository = iconPackRepository,
            iconPackGeneration = iconPackGeneration,
            onSelect = { app ->
                onPinApp(effectiveSlot, app.packageName, app.activityName, app.userId)
                showPinPicker = false
            },
            onDismiss = { showPinPicker = false },
        )
    }

    if (showAppPairDialog) {
        CreateAppPairDialog(
            slot = effectiveSlot,
            launchableApps = mruSnapshot.launchableApps,
            existingPinned = authoritativePinned,
            iconPackRepository = iconPackRepository,
            iconPackGeneration = iconPackGeneration,
            onDismiss = { showAppPairDialog = false },
            onSavePair = { primary, secondary ->
                onCreateAppPair(effectiveSlot, primary, secondary)
                showAppPairDialog = false
            },
        )
    }
}

@Composable
private fun PinAppPickerDialog(
    slot: PinnedSetSlot,
    launchableApps: List<LaunchableAppInfo>,
    alreadyPinned: List<PinnedItemSpec>,
    iconPackRepository: IconPackRepository<Bitmap>,
    iconPackGeneration: Long,
    onSelect: (LaunchableAppInfo) -> Unit,
    onDismiss: () -> Unit,
) {
    var query by remember { mutableStateOf("") }
    val pinnedSingleKeys = remember(alreadyPinned) {
        alreadyPinned.filter { !it.isAppPair }.map { it.primaryProfileKey }.toSet()
    }
    val filteredApps = remember(launchableApps, query, pinnedSingleKeys) {
        AppsCatalogFilter.filterLaunchableApps(launchableApps, query)
            .filter { it.profileKey !in pinnedSingleKeys }
    }
    val slotLabel = when (slot) {
        PinnedSetSlot.SHARED -> stringResource(R.string.apps_pinned_binding_shared)
        PinnedSetSlot.LEFT -> stringResource(R.string.apps_slot_left)
        PinnedSetSlot.RIGHT -> stringResource(R.string.apps_slot_right)
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Text(stringResource(R.string.apps_picker_title, slotLabel))
        },
        text = {
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                OutlinedTextField(
                    value = query,
                    onValueChange = { query = it },
                    label = { Text(stringResource(R.string.apps_picker_search)) },
                    leadingIcon = {
                        Icon(imageVector = SwitchrIcons.Search, contentDescription = null)
                    },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                if (filteredApps.isEmpty()) {
                    Text(
                        text = stringResource(R.string.apps_picker_empty),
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
                        items(filteredApps, key = { it.profileKey.toStorageKey() }) { app ->
                            Surface(
                                onClick = { onSelect(app) },
                                shape = RoundedCornerShape(12.dp),
                                color = MaterialTheme.colorScheme.surfaceContainerLow,
                            ) {
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(10.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    AppAsyncIcon(
                                        packageName = app.packageName,
                                        activityName = app.activityName,
                                        label = app.label,
                                        iconPackRepository = iconPackRepository,
                                        iconPackGeneration = iconPackGeneration,
                                        size = 36.dp,
                                        userId = app.userId,
                                    )
                                    Spacer(modifier = Modifier.width(10.dp))
                                    Column(modifier = Modifier.weight(1f)) {
                                        Row(
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                                        ) {
                                            Text(
                                                text = app.label,
                                                style = MaterialTheme.typography.bodyMedium,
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
                                            text = app.profileKey.toDiagnosticToken(),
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
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.apps_picker_close))
            }
        },
    )
}

@Composable
private fun CreateAppPairDialog(
    slot: PinnedSetSlot,
    launchableApps: List<LaunchableAppInfo>,
    existingPinned: List<PinnedItemSpec>,
    iconPackRepository: IconPackRepository<Bitmap>,
    iconPackGeneration: Long,
    onDismiss: () -> Unit,
    onSavePair: (LaunchableAppInfo, LaunchableAppInfo) -> Unit,
) {
    var primaryApp by remember { mutableStateOf<LaunchableAppInfo?>(null) }
    var secondaryApp by remember { mutableStateOf<LaunchableAppInfo?>(null) }
    var pickingForPrimary by remember { mutableStateOf<Boolean?>(null) }

    val slotLabel = when (slot) {
        PinnedSetSlot.SHARED -> stringResource(R.string.apps_pinned_binding_shared)
        PinnedSetSlot.LEFT -> stringResource(R.string.apps_slot_left)
        PinnedSetSlot.RIGHT -> stringResource(R.string.apps_slot_right)
    }
    val sameSelection = primaryApp != null &&
        secondaryApp != null &&
        primaryApp!!.profileKey == secondaryApp!!.profileKey
    val isDuplicate = primaryApp != null &&
        secondaryApp != null &&
        !sameSelection &&
        existingPinned.any { spec ->
            spec.primaryProfileKey == primaryApp!!.profileKey &&
                spec.secondaryProfileKey == secondaryApp!!.profileKey
        }
    val canSave = primaryApp != null && secondaryApp != null && !sameSelection && !isDuplicate

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.apps_pairs_dialog_title, slotLabel)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                AppPairMemberSelectorCard(
                    roleLabel = stringResource(R.string.apps_pairs_primary_label),
                    selected = primaryApp,
                    iconPackRepository = iconPackRepository,
                    iconPackGeneration = iconPackGeneration,
                    onClick = { pickingForPrimary = true },
                )

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.Center,
                ) {
                    OutlinedButton(
                        onClick = {
                            val prevFirst = primaryApp
                            primaryApp = secondaryApp
                            secondaryApp = prevFirst
                        },
                        enabled = primaryApp != null || secondaryApp != null,
                    ) {
                        Text("⇄  ${stringResource(R.string.apps_pairs_swap_desc)}")
                    }
                }

                AppPairMemberSelectorCard(
                    roleLabel = stringResource(R.string.apps_pairs_secondary_label),
                    selected = secondaryApp,
                    iconPackRepository = iconPackRepository,
                    iconPackGeneration = iconPackGeneration,
                    onClick = { pickingForPrimary = false },
                )

                if (sameSelection) {
                    Text(
                        text = stringResource(R.string.apps_pairs_same_warning),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                } else if (isDuplicate) {
                    Text(
                        text = stringResource(R.string.apps_pairs_duplicate_warning),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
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
            Button(
                onClick = {
                    val first = primaryApp
                    val second = secondaryApp
                    if (first != null && second != null && canSave) {
                        onSavePair(first, second)
                    }
                },
                enabled = canSave,
            ) {
                Text(stringResource(R.string.apps_pairs_save))
            }
        },
    )

    val pickingTarget = pickingForPrimary
    if (pickingTarget != null) {
        PinAppPickerDialog(
            slot = slot,
            launchableApps = launchableApps,
            alreadyPinned = emptyList(),
            iconPackRepository = iconPackRepository,
            iconPackGeneration = iconPackGeneration,
            onSelect = { app ->
                if (pickingTarget) {
                    primaryApp = app
                } else {
                    secondaryApp = app
                }
                pickingForPrimary = null
            },
            onDismiss = { pickingForPrimary = null },
        )
    }
}

@Composable
private fun AppPairMemberSelectorCard(
    roleLabel: String,
    selected: LaunchableAppInfo?,
    iconPackRepository: IconPackRepository<Bitmap>,
    iconPackGeneration: Long,
    onClick: () -> Unit,
) {
    Surface(
        onClick = onClick,
        shape = RoundedCornerShape(14.dp),
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Text(
                text = roleLabel,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            if (selected != null) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    AppAsyncIcon(
                        packageName = selected.packageName,
                        activityName = selected.activityName,
                        label = selected.label,
                        iconPackRepository = iconPackRepository,
                        iconPackGeneration = iconPackGeneration,
                        size = 32.dp,
                        userId = selected.userId,
                    )
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = selected.label,
                            style = MaterialTheme.typography.bodyMedium,
                            fontWeight = FontWeight.Medium,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Text(
                            text = selected.profileKey.toDiagnosticToken(),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    if (selected.isWorkProfile) {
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
            } else {
                Text(
                    text = stringResource(R.string.apps_pairs_select_placeholder),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.primary,
                )
            }
        }
    }
}

@Composable
internal fun AppAsyncIcon(
    packageName: String,
    activityName: String?,
    label: String,
    iconPackRepository: IconPackRepository<Bitmap>,
    iconPackGeneration: Long,
    modifier: Modifier = Modifier,
    size: Dp = 40.dp,
    onAccentResolved: ((Int) -> Unit)? = null,
    userId: Int = AppProfileKey.PERSONAL_USER_ID,
) {
    val cached = remember(packageName, activityName, userId, iconPackGeneration) {
        iconPackRepository.peekMemoryIcon(packageName, activityName, userId)
    }
    val resolved by produceState(
        initialValue = cached,
        packageName,
        activityName,
        userId,
        iconPackGeneration,
    ) {
        value = cached ?: iconPackRepository.resolveAppIcon(packageName, activityName, userId)
    }
    LaunchedEffect(resolved) {
        resolved?.accentColorArgb?.let { onAccentResolved?.invoke(it) }
    }

    val bitmap = resolved?.bitmap
    if (bitmap != null) {
        Image(
            bitmap = bitmap.asImageBitmap(),
            contentDescription = label,
            modifier = modifier
                .size(size)
                .clip(RoundedCornerShape(10.dp)),
        )
    } else {
        Box(
            modifier = modifier
                .size(size)
                .clip(CircleShape)
                .background(MaterialTheme.colorScheme.primaryContainer),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                text = label.take(1).uppercase(),
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.onPrimaryContainer,
                fontWeight = FontWeight.Bold,
            )
        }
    }
}
