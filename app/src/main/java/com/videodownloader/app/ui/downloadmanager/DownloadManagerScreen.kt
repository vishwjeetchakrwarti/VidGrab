package com.videodownloader.app.ui.downloadmanager

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.res.Configuration
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.CloudDownload
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.viewmodel.compose.viewModel
import coil.compose.AsyncImage
import com.videodownloader.app.data.model.DownloadItem
import com.videodownloader.app.data.model.DownloadStatus
import com.videodownloader.app.data.model.SponsorBlockStatus
import com.videodownloader.app.data.storage.StoragePublisher
import com.videodownloader.app.ui.components.PillChip
import com.videodownloader.app.ui.theme.LocalActionGradient
import com.videodownloader.app.ui.theme.LocalChipPalette
import com.videodownloader.app.ui.theme.ThumbnailGradient
import com.videodownloader.app.ui.theme.tabular
import kotlinx.coroutines.launch
import java.util.Locale

@Composable
fun DownloadManagerScreen(
    onOpenHome: () -> Unit = {},
    onOpenChooseQuality: (String) -> Unit = {},
    snackbarHostState: SnackbarHostState = remember { SnackbarHostState() },
    viewModel: DownloadManagerViewModel = viewModel(),
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val configuration = LocalConfiguration.current
    val isLandscape = configuration.orientation == Configuration.ORIENTATION_LANDSCAPE ||
        configuration.screenWidthDp >= 600

    val items by viewModel.visibleDownloads.collectAsState()
    val allItems by viewModel.allDownloads.collectAsState()
    val selectedFilter by viewModel.selectedFilter.collectAsState()
    val activeCount by viewModel.activeCount.collectAsState()

    var deleteConfirmTarget by remember { mutableStateOf<DownloadItem?>(null) }

    val deletePermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartIntentSenderForResult()
    ) { result ->
        viewModel.onMediaDeletePermissionResult(result.resultCode == Activity.RESULT_OK)
    }

    LaunchedEffect(Unit) {
        viewModel.events.collect { event ->
            when (event) {
                is DownloadManagerEvent.ShowSnackbar -> snackbarHostState.showSnackbar(event.message)
                is DownloadManagerEvent.OpenChooseQuality -> onOpenChooseQuality(event.fetchId)
                is DownloadManagerEvent.RequestMediaDeletePermission -> {
                    runCatching {
                        deletePermissionLauncher.launch(
                            IntentSenderRequest.Builder(event.intentSender).build()
                        )
                    }.onFailure {
                        viewModel.onMediaDeletePermissionResult(false)
                    }
                }
            }
        }
    }

    fun openPublishedItem(item: DownloadItem) {
        val uri = item.outputUri
        if (uri.isNullOrBlank()) {
            scope.launch { snackbarHostState.showSnackbar("File location unavailable") }
            return
        }
        try {
            context.startActivity(StoragePublisher.buildOpenIntent(uri, item.mimeType))
        } catch (_: ActivityNotFoundException) {
            scope.launch { snackbarHostState.showSnackbar("No app found to open this file") }
        }
    }

    fun sharePublishedItem(item: DownloadItem) {
        val uri = item.outputUri
        if (uri.isNullOrBlank()) {
            scope.launch { snackbarHostState.showSnackbar("File location unavailable") }
            return
        }
        runCatching {
            val intent = StoragePublisher.buildShareIntent(uri, item.mimeType, item.title)
            context.startActivity(android.content.Intent.createChooser(intent, "Share ${item.title}"))
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
            .statusBarsPadding()
    ) {
        // Top header
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 20.dp, vertical = 14.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = "Downloads",
                style = MaterialTheme.typography.headlineSmall,
                color = MaterialTheme.colorScheme.onSurface,
            )
        }

        // Filter chip row (Design §8)
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState())
                .padding(horizontal = 20.dp, vertical = 4.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            DownloadFilter.entries.forEach { filter ->
                val isSelected = filter == selectedFilter
                Surface(
                    modifier = Modifier
                        .height(34.dp)
                        .clip(RoundedCornerShape(17.dp))
                        .clickable { viewModel.selectFilter(filter) },
                    shape = RoundedCornerShape(17.dp),
                    color = if (isSelected) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surface,
                    border = if (isSelected) null else BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 14.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Text(
                            text = filter.label,
                            style = MaterialTheme.typography.labelLarge.copy(
                                fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Medium
                            ),
                            color = if (isSelected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        if (filter == DownloadFilter.ACTIVE && activeCount > 0) {
                            Box(
                                modifier = Modifier
                                    .height(18.dp)
                                    .widthIn(min = 18.dp)
                                    .clip(CircleShape)
                                    .background(MaterialTheme.colorScheme.primary)
                                    .padding(horizontal = 5.dp),
                                contentAlignment = Alignment.Center,
                            ) {
                                Text(
                                    text = activeCount.toString(),
                                    style = MaterialTheme.typography.labelSmall.tabular().copy(
                                        fontSize = 10.sp,
                                        fontWeight = FontWeight.Bold,
                                    ),
                                    color = MaterialTheme.colorScheme.onPrimary,
                                )
                            }
                        }
                    }
                }
            }
        }

        Spacer(Modifier.height(10.dp))

        if (items.isEmpty()) {
            DownloadEmptyState(
                hasAnyItems = allItems.isNotEmpty(),
                filter = selectedFilter,
                onExplore = onOpenHome,
                onShowAll = { viewModel.selectFilter(DownloadFilter.ALL) },
            )
        } else {
            LazyVerticalGrid(
                columns = GridCells.Fixed(if (isLandscape) 2 else 1),
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(start = 20.dp, end = 20.dp, top = 4.dp, bottom = 112.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                items(items, key = { it.id }) { item ->
                    SwipeableDownloadCard(
                        item = item,
                        onTap = {
                            when {
                                item.status == DownloadStatus.COMPLETED -> openPublishedItem(item)
                                item.status == DownloadStatus.FAILED && item.isSkipped ->
                                    viewModel.chooseQualityForSkipped(item)
                                item.status == DownloadStatus.FAILED -> viewModel.retry(item)
                                else -> {}
                            }
                        },
                        onPause = { viewModel.pause(item) },
                        onResume = { viewModel.resume(item) },
                        onCancelOrDelete = { deleteConfirmTarget = item },
                        onOpen = { openPublishedItem(item) },
                        onShare = { sharePublishedItem(item) },
                        onRetry = { viewModel.retry(item) },
                        onChooseQuality = { viewModel.chooseQualityForSkipped(item) },
                    )
                }
            }
        }
    }

    deleteConfirmTarget?.let { target ->
        DeleteDownloadDialog(
            item = target,
            onDismiss = { deleteConfirmTarget = null },
            onConfirm = { deleteFile ->
                deleteConfirmTarget = null
                viewModel.deleteItem(target, deleteFile)
            },
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun SwipeableDownloadCard(
    item: DownloadItem,
    onTap: () -> Unit,
    onPause: () -> Unit,
    onResume: () -> Unit,
    onCancelOrDelete: () -> Unit,
    onOpen: () -> Unit,
    onShare: () -> Unit,
    onRetry: () -> Unit,
    onChooseQuality: () -> Unit,
) {
    val canSwipeRight = item.status == DownloadStatus.ACTIVE || item.status == DownloadStatus.PAUSED
    val dismissState = rememberSwipeToDismissBoxState(
        confirmValueChange = { value ->
            when (value) {
                SwipeToDismissBoxValue.StartToEnd -> {
                    if (item.status == DownloadStatus.ACTIVE) onPause()
                    else if (item.status == DownloadStatus.PAUSED) onResume()
                    false
                }
                SwipeToDismissBoxValue.EndToStart -> {
                    onCancelOrDelete()
                    false
                }
                SwipeToDismissBoxValue.Settled -> false
            }
        }
    )

    SwipeToDismissBox(
        state = dismissState,
        enableDismissFromStartToEnd = canSwipeRight,
        enableDismissFromEndToStart = true,
        backgroundContent = {
            val direction = dismissState.dismissDirection
            val isStartToEnd = direction == SwipeToDismissBoxValue.StartToEnd
            val bgColor = when (direction) {
                SwipeToDismissBoxValue.StartToEnd -> MaterialTheme.colorScheme.primaryContainer
                SwipeToDismissBoxValue.EndToStart -> MaterialTheme.colorScheme.errorContainer
                SwipeToDismissBoxValue.Settled -> Color.Transparent
            }
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .clip(RoundedCornerShape(16.dp))
                    .background(bgColor)
                    .padding(horizontal = 20.dp),
                contentAlignment = if (isStartToEnd) Alignment.CenterStart else Alignment.CenterEnd,
            ) {
                if (direction != SwipeToDismissBoxValue.Settled) {
                    val icon = when {
                        isStartToEnd && item.status == DownloadStatus.ACTIVE -> Icons.Rounded.Pause
                        isStartToEnd -> Icons.Rounded.PlayArrow
                        else -> Icons.Rounded.DeleteOutline
                    }
                    val tint = if (isStartToEnd) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error
                    Icon(imageVector = icon, contentDescription = null, tint = tint)
                }
            }
        },
        content = {
            DownloadRowCard(
                item = item,
                onTap = onTap,
                onPause = onPause,
                onResume = onResume,
                onCancelOrDelete = onCancelOrDelete,
                onOpen = onOpen,
                onShare = onShare,
                onRetry = onRetry,
                onChooseQuality = onChooseQuality,
            )
        },
    )
}

@Composable
private fun DownloadRowCard(
    item: DownloadItem,
    onTap: () -> Unit,
    onPause: () -> Unit,
    onResume: () -> Unit,
    onCancelOrDelete: () -> Unit,
    onOpen: () -> Unit,
    onShare: () -> Unit,
    onRetry: () -> Unit,
    onChooseQuality: () -> Unit,
) {
    var menuExpanded by remember { mutableStateOf(false) }
    val chips = LocalChipPalette.current

    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .clickable(
                enabled = item.status == DownloadStatus.COMPLETED || item.status == DownloadStatus.FAILED,
                onClick = onTap,
            ),
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
    ) {
        Row(
            modifier = Modifier.padding(16.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            // Left thumbnail: 80 x 56 dp
            Box(
                modifier = Modifier
                    .width(80.dp)
                    .height(56.dp)
                    .clip(RoundedCornerShape(12.dp))
                    .background(ThumbnailGradient),
                contentAlignment = Alignment.Center,
            ) {
                if (!item.thumbnailUrl.isNullOrBlank()) {
                    AsyncImage(
                        model = item.thumbnailUrl,
                        contentDescription = null,
                        contentScale = ContentScale.Crop,
                        modifier = Modifier.fillMaxSize(),
                    )
                } else {
                    val isAudioOnly = item.mimeType?.startsWith("audio/") == true ||
                        (item.selection.mix == null && item.selection.video == null && item.selection.audio.isNotEmpty())
                    val icon = if (isAudioOnly) {
                        Icons.Rounded.MusicNote
                    } else {
                        Icons.Rounded.Movie
                    }
                    Icon(
                        imageVector = icon,
                        contentDescription = null,
                        tint = Color.White,
                        modifier = Modifier.size(24.dp),
                    )
                }

                val durationLabel = item.durationMs?.let(::formatDuration)
                val badgeText = durationLabel ?: item.outputContainer.uppercase(Locale.US)
                Box(
                    modifier = Modifier
                        .align(Alignment.BottomEnd)
                        .padding(4.dp)
                        .clip(RoundedCornerShape(6.dp))
                        .background(Color.Black.copy(alpha = 0.72f))
                        .padding(horizontal = 5.dp, vertical = 1.dp),
                ) {
                    Text(
                        text = badgeText,
                        style = MaterialTheme.typography.labelSmall.tabular().copy(fontSize = 10.sp),
                        color = Color.White,
                    )
                }
            }

            Spacer(Modifier.width(12.dp))

            // Center details
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = item.displayName ?: item.title,
                    style = MaterialTheme.typography.bodyLarge.copy(fontWeight = FontWeight.Medium),
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                Spacer(Modifier.height(4.dp))

                val isSkipped = item.status == DownloadStatus.FAILED && item.isSkipped
                val statusText = when {
                    isSkipped -> "Skipped · ${item.skipReason ?: "Unavailable"}"
                    item.status == DownloadStatus.QUEUED -> "Queued"
                    item.status == DownloadStatus.ACTIVE -> buildActiveStatusText(item)
                    item.status == DownloadStatus.MERGING -> "Merging audio and video..."
                    item.status == DownloadStatus.SAVING -> "Saving... ${item.progressPercent}%"
                    item.status == DownloadStatus.PAUSED -> "Paused · ${item.progressPercent}%"
                    item.status == DownloadStatus.COMPLETED -> {
                        val sizeStr = item.finalSizeBytes?.let { formatBytes(it) }
                        if (sizeStr != null) "Completed · $sizeStr" else "Completed"
                    }
                    else -> item.errorMessage?.takeIf { it.isNotBlank() } ?: "Failed · Tap to retry"
                }

                Text(
                    text = statusText,
                    style = MaterialTheme.typography.bodyMedium.tabular(),
                    color = when {
                        isSkipped -> chips.warningText
                        item.status == DownloadStatus.FAILED -> MaterialTheme.colorScheme.error
                        else -> MaterialTheme.colorScheme.onSurfaceVariant
                    },
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )

                if (item.status == DownloadStatus.COMPLETED &&
                    item.sponsorBlockStatus in listOf(
                        SponsorBlockStatus.APPLIED,
                        SponsorBlockStatus.UNAVAILABLE,
                        SponsorBlockStatus.FAILED,
                    )
                ) {
                    Spacer(Modifier.height(4.dp))
                    val (sbText, sbFill, sbContent) = when (item.sponsorBlockStatus) {
                        SponsorBlockStatus.APPLIED -> Triple("SponsorBlock applied", chips.successFill, chips.successText)
                        SponsorBlockStatus.UNAVAILABLE -> Triple("SponsorBlock unavailable", chips.warningFill, chips.warningText)
                        else -> Triple("SponsorBlock failed", chips.warningFill, chips.warningText)
                    }
                    PillChip(
                        text = sbText,
                        backgroundColor = sbFill,
                        contentColor = sbContent,
                    )
                }

                if (item.isInActiveGroup()) {
                    Spacer(Modifier.height(8.dp))
                    if (item.streamProgress.size >= 2 &&
                        item.status != DownloadStatus.SAVING &&
                        item.status != DownloadStatus.QUEUED
                    ) {
                        DualStreamProgressBars(
                            streams = item.streamProgress,
                            isPaused = item.status == DownloadStatus.PAUSED,
                        )
                    } else {
                        DownloadProgressBar(item = item)
                    }
                }
            }

            Spacer(Modifier.width(4.dp))

            // Right overflow menu (48 dp tap target)
            Box {
                IconButton(
                    onClick = { menuExpanded = true },
                    modifier = Modifier.size(48.dp),
                ) {
                    Icon(
                        imageVector = Icons.Rounded.MoreVert,
                        contentDescription = "More options",
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                DropdownMenu(
                    expanded = menuExpanded,
                    onDismissRequest = { menuExpanded = false },
                ) {
                    when (item.status) {
                        DownloadStatus.ACTIVE -> {
                            DropdownMenuItem(
                                text = { Text("Pause") },
                                onClick = { menuExpanded = false; onPause() },
                            )
                            DropdownMenuItem(
                                text = { Text("Cancel") },
                                onClick = { menuExpanded = false; onCancelOrDelete() },
                            )
                        }
                        DownloadStatus.QUEUED,
                        DownloadStatus.MERGING,
                        DownloadStatus.SAVING -> {
                            DropdownMenuItem(
                                text = { Text("Cancel") },
                                onClick = { menuExpanded = false; onCancelOrDelete() },
                            )
                        }
                        DownloadStatus.PAUSED -> {
                            DropdownMenuItem(
                                text = { Text("Resume") },
                                onClick = { menuExpanded = false; onResume() },
                            )
                            DropdownMenuItem(
                                text = { Text("Cancel") },
                                onClick = { menuExpanded = false; onCancelOrDelete() },
                            )
                        }
                        DownloadStatus.COMPLETED -> {
                            DropdownMenuItem(
                                text = { Text("Open") },
                                onClick = { menuExpanded = false; onOpen() },
                            )
                            DropdownMenuItem(
                                text = { Text("Share") },
                                onClick = { menuExpanded = false; onShare() },
                            )
                            DropdownMenuItem(
                                text = { Text("Delete") },
                                onClick = { menuExpanded = false; onCancelOrDelete() },
                            )
                        }
                        DownloadStatus.FAILED -> {
                            if (item.isSkipped) {
                                DropdownMenuItem(
                                    text = { Text("Choose quality") },
                                    onClick = { menuExpanded = false; onChooseQuality() },
                                )
                            } else {
                                DropdownMenuItem(
                                    text = { Text("Retry") },
                                    onClick = { menuExpanded = false; onRetry() },
                                )
                            }
                            DropdownMenuItem(
                                text = { Text("Delete") },
                                onClick = { menuExpanded = false; onCancelOrDelete() },
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun DualStreamProgressBars(
    streams: List<com.videodownloader.app.data.model.StreamProgressInfo>,
    isPaused: Boolean,
) {
    val trackShape = RoundedCornerShape(2.dp)
    val gradient = LocalActionGradient.current
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        streams.forEach { bar ->
            val pct = bar.progressPercent.coerceIn(0, 100)
            val fraction = (pct / 100f).coerceIn(0f, 1f)
            val sizeSuffix = bar.totalBytes?.takeIf { it > 0L }?.let { " · ${formatBytes(it)}" }.orEmpty()
            val metricText = when {
                bar.isCompleted -> "Done$sizeSuffix"
                isPaused -> "Paused · $pct%$sizeSuffix"
                else -> "$pct% · ${formatSpeed(bar.speedBytesPerSec)}$sizeSuffix"
            }
            Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = bar.label,
                        style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Medium),
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f).padding(end = 8.dp),
                    )
                    Text(
                        text = metricText,
                        style = MaterialTheme.typography.labelSmall.tabular(),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                    )
                }
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(4.dp)
                        .clip(trackShape)
                        .background(MaterialTheme.colorScheme.surfaceVariant),
                ) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth(fraction)
                            .fillMaxHeight()
                            .let { mod ->
                                if (isPaused) mod.background(MaterialTheme.colorScheme.outline)
                                else mod.background(gradient)
                            },
                    )
                }
            }
        }
    }
}

@Composable
private fun DownloadProgressBar(item: DownloadItem) {
    val trackShape = RoundedCornerShape(2.dp)
    when (item.status) {
        DownloadStatus.MERGING,
        DownloadStatus.QUEUED -> {
            LinearProgressIndicator(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(4.dp)
                    .clip(trackShape),
                color = MaterialTheme.colorScheme.primary,
                trackColor = MaterialTheme.colorScheme.surfaceVariant,
            )
        }
        DownloadStatus.PAUSED -> {
            val fraction = (item.progressPercent / 100f).coerceIn(0f, 1f)
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(4.dp)
                    .clip(trackShape)
                    .background(MaterialTheme.colorScheme.surfaceVariant),
            ) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth(fraction)
                        .fillMaxHeight()
                        .background(MaterialTheme.colorScheme.outline),
                )
            }
        }
        DownloadStatus.ACTIVE,
        DownloadStatus.SAVING -> {
            val fraction = (item.progressPercent / 100f).coerceIn(0f, 1f)
            val gradient = LocalActionGradient.current
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(4.dp)
                    .clip(trackShape)
                    .background(MaterialTheme.colorScheme.surfaceVariant),
            ) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth(fraction)
                        .fillMaxHeight()
                        .background(gradient),
                )
            }
        }
        else -> {}
    }
}

@Composable
private fun DownloadEmptyState(
    hasAnyItems: Boolean,
    filter: DownloadFilter,
    onExplore: () -> Unit,
    onShowAll: () -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = 32.dp)
            .padding(bottom = 96.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Icon(
            imageVector = Icons.Outlined.CloudDownload,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.outline,
            modifier = Modifier.size(64.dp),
        )
        Spacer(Modifier.height(16.dp))
        Text(
            text = if (hasAnyItems) "No ${filter.label.lowercase(Locale.US)} downloads" else "No downloads yet",
            style = MaterialTheme.typography.titleMedium,
            color = MaterialTheme.colorScheme.onSurface,
        )
        Spacer(Modifier.height(6.dp))
        Text(
            text = if (hasAnyItems) {
                "Items matching this filter will appear here."
            } else {
                "Paste a video link on Home or open the Browser to start saving."
            },
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = androidx.compose.ui.text.style.TextAlign.Center,
        )
        Spacer(Modifier.height(16.dp))
        OutlinedButton(
            onClick = if (hasAnyItems) onShowAll else onExplore,
            shape = RoundedCornerShape(14.dp),
        ) {
            Text(if (hasAnyItems) "Show all downloads" else "Go to Home")
        }
    }
}

@Composable
private fun DeleteDownloadDialog(
    item: DownloadItem,
    onDismiss: () -> Unit,
    onConfirm: (Boolean) -> Unit,
) {
    val isOngoing = item.isInActiveGroup() && item.status != DownloadStatus.PAUSED
    var deleteFile by remember(item.id) { mutableStateOf(item.status == DownloadStatus.COMPLETED && !item.outputUri.isNullOrBlank()) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Text(
                text = when {
                    isOngoing -> "Cancel download?"
                    item.status == DownloadStatus.COMPLETED -> "Delete this download?"
                    else -> "Remove download?"
                },
                style = MaterialTheme.typography.titleMedium,
            )
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(
                    text = item.displayName ?: item.title,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                if (item.status == DownloadStatus.COMPLETED && !item.outputUri.isNullOrBlank()) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(10.dp))
                            .clickable { deleteFile = !deleteFile }
                            .padding(vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Checkbox(
                            checked = deleteFile,
                            onCheckedChange = { deleteFile = it },
                        )
                        Spacer(Modifier.width(4.dp))
                        Text(
                            text = "Also delete file from device",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurface,
                        )
                    }
                }
            }
        },
        confirmButton = {
            TextButton(
                onClick = { onConfirm(deleteFile) },
                colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error),
            ) {
                Text(if (isOngoing) "Cancel download" else "Remove")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text("Keep")
            }
        },
    )
}

private fun buildActiveStatusText(item: DownloadItem): String {
    val speed = formatSpeed(item.speedBytesPerSec)
    val eta = item.etaSeconds?.takeIf { it > 0 }?.let { " · ETA ${formatDuration(it * 1000L)}" }.orEmpty()
    return "Downloading... ${item.progressPercent}% · $speed$eta"
}

private fun formatSpeed(bytesPerSec: Long): String {
    if (bytesPerSec <= 0L) return "0.0 MB/s"
    return if (bytesPerSec >= 1024L * 1024L) {
        "%.1f MB/s".format(Locale.US, bytesPerSec / (1024.0 * 1024.0))
    } else {
        "%.0f KB/s".format(Locale.US, bytesPerSec / 1024.0)
    }
}

private fun formatDuration(durationMs: Long): String {
    val totalSec = (durationMs / 1000L).coerceAtLeast(0L)
    val h = totalSec / 3600
    val m = (totalSec % 3600) / 60
    val s = totalSec % 60
    return if (h > 0) "%d:%02d:%02d".format(Locale.US, h, m, s) else "%d:%02d".format(Locale.US, m, s)
}

private fun formatBytes(bytes: Long): String = when {
    bytes >= 1024L * 1024L * 1024L -> "%.2f GB".format(Locale.US, bytes / (1024.0 * 1024.0 * 1024.0))
    bytes >= 1024L * 1024L -> "%.1f MB".format(Locale.US, bytes / (1024.0 * 1024.0))
    bytes >= 1024L -> "%.0f KB".format(Locale.US, bytes / 1024.0)
    else -> "$bytes B"
}
