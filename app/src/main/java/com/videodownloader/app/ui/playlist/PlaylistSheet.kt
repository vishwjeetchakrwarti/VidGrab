package com.videodownloader.app.ui.playlist

import android.view.HapticFeedbackConstants
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.PlaylistPlay
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import coil.compose.AsyncImage
import com.videodownloader.app.data.engine.PlaylistCheckResult
import com.videodownloader.app.data.engine.PlaylistSessionState
import com.videodownloader.app.data.engine.RouteResult
import com.videodownloader.app.data.model.PlaylistQualityChoice
import com.videodownloader.app.data.model.PlaylistQualityKind
import com.videodownloader.app.ui.components.GradientButton
import com.videodownloader.app.ui.quickpopup.QuickDownloadErrorSection
import com.videodownloader.app.ui.quickpopup.QuickTab
import com.videodownloader.app.ui.quickpopup.SheetOrigin
import com.videodownloader.app.ui.theme.LocalChipPalette
import com.videodownloader.app.ui.theme.ThumbnailGradient

/**
 * Playlist Quick Download sheet matching V5 Engine Spec §2.5 & Design Spec §14.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PlaylistSheet(
    origin: SheetOrigin,
    sourceUrl: String,
    sourceLabel: String,
    isChecking: Boolean,
    retryStatus: Pair<Int, Int>?,
    checkResult: PlaylistCheckResult?,
    session: PlaylistSessionState?,
    onDownload: (PlaylistSessionState, PlaylistQualityChoice) -> Unit,
    onMoreOptions: (PlaylistSessionState) -> Unit,
    onRetry: () -> Unit,
    onOpenInBrowser: () -> Unit = {},
    onCheckUpdates: () -> Unit = {},
    onDismiss: () -> Unit,
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        shape = RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp),
        containerColor = MaterialTheme.colorScheme.surface,
        dragHandle = {
            Box(
                modifier = Modifier
                    .padding(vertical = 12.dp)
                    .size(width = 36.dp, height = 4.dp)
                    .clip(CircleShape)
                    .background(MaterialTheme.colorScheme.outline)
            )
        }
    ) {
        PlaylistSheetContent(
            origin = origin,
            sourceUrl = sourceUrl,
            sourceLabel = sourceLabel,
            isChecking = isChecking,
            retryStatus = retryStatus,
            checkResult = checkResult,
            session = session,
            onDownload = onDownload,
            onMoreOptions = onMoreOptions,
            onRetry = onRetry,
            onOpenInBrowser = onOpenInBrowser,
            onCheckUpdates = onCheckUpdates,
            onDismiss = onDismiss,
        )
    }
}

@Composable
fun PlaylistSheetContent(
    origin: SheetOrigin,
    sourceUrl: String,
    sourceLabel: String,
    isChecking: Boolean,
    retryStatus: Pair<Int, Int>?,
    checkResult: PlaylistCheckResult?,
    session: PlaylistSessionState?,
    onDownload: (PlaylistSessionState, PlaylistQualityChoice) -> Unit,
    onMoreOptions: (PlaylistSessionState) -> Unit,
    onRetry: () -> Unit,
    onOpenInBrowser: () -> Unit = {},
    onCheckUpdates: () -> Unit = {},
    onDismiss: () -> Unit,
) {
    val view = LocalView.current
    val chips = LocalChipPalette.current

    var isAudioTab by remember(session?.id) {
        mutableStateOf(session?.sheetIsAudioTab ?: false)
    }
    var selectedHeight by remember(session?.id) {
        mutableIntStateOf(session?.sheetVideoHeight ?: 1080)
    }
    var selectedKbps by remember(session?.id) {
        mutableIntStateOf(session?.sheetAudioKbps ?: 128)
    }

    val info = session?.info
    val videoQualities = remember {
        listOf(
            2160 to "4K",
            1080 to "1080p",
            720 to "720p",
            480 to "480p",
            360 to "360p",
        )
    }
    val audioQualities = remember {
        listOf(160, 128, 60, 48)
    }

    val displayCaption = remember(info, sourceLabel) {
        if (info == null) {
            sourceLabel
        } else {
            val base = "from ${info.sourceLabel} · ${info.entries.size} videos"
            if (info.unavailableCount > 0) "$base · ${info.unavailableCount} unavailable" else base
        }
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 20.dp)
            .navigationBarsPadding()
            .padding(bottom = 16.dp),
    ) {
        Text(
            text = "Playlist",
            style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold),
            color = MaterialTheme.colorScheme.primary,
        )
        Spacer(Modifier.height(8.dp))

        // Header row: 56 dp thumbnail with playlist_play badge bottom right
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(
                modifier = Modifier
                    .size(56.dp)
                    .clip(RoundedCornerShape(14.dp))
                    .background(ThumbnailGradient),
                contentAlignment = Alignment.Center,
            ) {
                if (!info?.firstThumbnailUrl.isNullOrBlank()) {
                    AsyncImage(
                        model = info?.firstThumbnailUrl,
                        contentDescription = null,
                        contentScale = ContentScale.Crop,
                        modifier = Modifier.fillMaxSize(),
                    )
                }
                Box(
                    modifier = Modifier
                        .align(Alignment.BottomEnd)
                        .padding(3.dp)
                        .size(20.dp)
                        .clip(CircleShape)
                        .background(MaterialTheme.colorScheme.surface.copy(alpha = 0.85f)),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = Icons.AutoMirrored.Rounded.PlaylistPlay,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(14.dp),
                    )
                }
            }

            Spacer(Modifier.width(12.dp))

            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = info?.title ?: sourceUrl,
                    style = MaterialTheme.typography.bodyLarge.copy(fontWeight = FontWeight.SemiBold),
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = if (isChecking && info == null) 1 else 2,
                    overflow = TextOverflow.Ellipsis,
                )
                Spacer(Modifier.height(2.dp))
                Text(
                    text = displayCaption,
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }

            Spacer(Modifier.width(8.dp))

            IconButton(
                onClick = onDismiss,
                modifier = Modifier
                    .size(40.dp)
                    .clip(CircleShape)
                    .background(MaterialTheme.colorScheme.surfaceVariant),
            ) {
                Icon(
                    imageVector = Icons.Rounded.Close,
                    contentDescription = "Close",
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(20.dp),
                )
            }
        }

        Spacer(Modifier.height(16.dp))

        when {
            checkResult is PlaylistCheckResult.EmptyPlaylist && !isChecking -> {
                PlaylistTerminalCard(
                    title = "This playlist is empty",
                    body = "There are no videos to download.",
                    fill = chips.errorFill,
                    iconTint = chips.errorText,
                    onClose = onDismiss,
                )
            }
            checkResult is PlaylistCheckResult.AllUnavailable && !isChecking -> {
                PlaylistTerminalCard(
                    title = "No videos can be downloaded",
                    body = "Every video in this playlist is private, removed or blocked in your region.",
                    fill = chips.errorFill,
                    iconTint = chips.errorText,
                    onClose = onDismiss,
                )
            }
            checkResult is PlaylistCheckResult.Failure && !isChecking -> {
                QuickDownloadErrorSection(
                    origin = origin,
                    routeError = checkResult.routeError,
                    onOpenInBrowser = onOpenInBrowser,
                    onRetry = onRetry,
                    onCheckUpdates = onCheckUpdates,
                    onClose = onDismiss,
                )
            }
            else -> {
                // Segmented Control: Video | Audio (44 dp high)
                Surface(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(44.dp),
                    shape = CircleShape,
                    color = MaterialTheme.colorScheme.surfaceVariant,
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxSize()
                            .padding(3.dp),
                    ) {
                        PlaylistSegmentButton(
                            label = "Video",
                            selected = !isAudioTab,
                            onClick = {
                                isAudioTab = false
                                session?.sheetIsAudioTab = false
                            },
                            modifier = Modifier.weight(1f),
                        )
                        PlaylistSegmentButton(
                            label = "Audio",
                            selected = isAudioTab,
                            onClick = {
                                isAudioTab = true
                                session?.sheetIsAudioTab = true
                            },
                            modifier = Modifier.weight(1f),
                        )
                    }
                }

                Spacer(Modifier.height(12.dp))

                if (isChecking) {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        repeat(3) {
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(52.dp)
                                    .clip(RoundedCornerShape(14.dp))
                                    .background(MaterialTheme.colorScheme.surfaceVariant),
                            )
                        }
                        Spacer(Modifier.height(4.dp))
                        val checkText = retryStatus?.let { (a, m) ->
                            "Retrying ($a of $m)..."
                        } ?: "Checking playlist..."
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.Center,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(14.dp),
                                strokeWidth = 2.dp,
                                color = MaterialTheme.colorScheme.primary,
                            )
                            Spacer(Modifier.width(8.dp))
                            Text(
                                text = checkText,
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                } else {
                    LazyColumn(
                        modifier = Modifier.heightIn(max = 264.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        if (!isAudioTab) {
                            items(videoQualities.size) { idx ->
                                val (h, label) = videoQualities[idx]
                                PlaylistDefaultQualityRow(
                                    label = label,
                                    isSelected = selectedHeight == h,
                                    onClick = {
                                        view.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                                        selectedHeight = h
                                        session?.sheetVideoHeight = h
                                    }
                                )
                            }
                        } else {
                            items(audioQualities.size) { idx ->
                                val kbps = audioQualities[idx]
                                PlaylistDefaultQualityRow(
                                    label = "$kbps kbps",
                                    isSelected = selectedKbps == kbps,
                                    onClick = {
                                        view.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                                        selectedKbps = kbps
                                        session?.sheetAudioKbps = kbps
                                    }
                                )
                            }
                        }
                    }

                    if (isAudioTab) {
                        Spacer(Modifier.height(8.dp))
                        Text(
                            text = "Saved in the original audio format, no conversion.",
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }

                    Spacer(Modifier.height(8.dp))
                    Text(
                        text = "* If your chosen quality isn't available for a video, that video is skipped. For accurate quality, tap More Options.",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )

                    if (info?.truncatedAt500 == true) {
                        Spacer(Modifier.height(4.dp))
                        Text(
                            text = "Only the first 500 videos are included.",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }

                Spacer(Modifier.height(16.dp))

                // More Options (40%) + Download (60%)
                val readySession = if (!isChecking && session != null) session else null
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    OutlinedButton(
                        onClick = { readySession?.let(onMoreOptions) },
                        enabled = readySession != null,
                        modifier = Modifier
                            .weight(0.4f)
                            .height(52.dp),
                        shape = CircleShape,
                        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
                    ) {
                        Text(
                            text = "More Options",
                            style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.SemiBold),
                            maxLines = 1,
                        )
                    }

                    Box(modifier = Modifier.weight(0.6f)) {
                        GradientButton(
                            text = "Download",
                            icon = Icons.Rounded.Download,
                            height = 52.dp,
                            enabled = readySession != null,
                            onClick = {
                                readySession?.let { s ->
                                    val choice = if (!isAudioTab) {
                                        val label = if (selectedHeight >= 2160) "4K" else "${selectedHeight}p"
                                        PlaylistQualityChoice(
                                            kind = PlaylistQualityKind.VIDEO,
                                            heightPx = selectedHeight,
                                            displayLabel = label,
                                        )
                                    } else {
                                        PlaylistQualityChoice(
                                            kind = PlaylistQualityKind.AUDIO,
                                            bitrateKbps = selectedKbps,
                                            displayLabel = "$selectedKbps kbps",
                                        )
                                    }
                                    onDownload(s, choice)
                                }
                            }
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun PlaylistSegmentButton(
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Surface(
        modifier = modifier
            .fillMaxHeight()
            .clip(CircleShape)
            .clickable(onClick = onClick),
        shape = CircleShape,
        color = if (selected) MaterialTheme.colorScheme.surface else Color.Transparent,
        tonalElevation = if (selected) 2.dp else 0.dp,
    ) {
        Box(contentAlignment = Alignment.Center) {
            Text(
                text = label,
                style = MaterialTheme.typography.labelLarge.copy(
                    fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium
                ),
                color = if (selected) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun PlaylistDefaultQualityRow(
    label: String,
    isSelected: Boolean,
    onClick: () -> Unit,
) {
    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .height(52.dp)
            .clip(RoundedCornerShape(14.dp))
            .clickable(onClick = onClick),
        shape = RoundedCornerShape(14.dp),
        color = if (isSelected) MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.45f)
        else MaterialTheme.colorScheme.surfaceVariant,
        border = if (isSelected) BorderStroke(1.5.dp, MaterialTheme.colorScheme.primary) else null,
    ) {
        Row(
            modifier = Modifier
                .fillMaxSize()
                .padding(horizontal = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            RadioButton(
                selected = isSelected,
                onClick = onClick,
            )
            Spacer(Modifier.width(8.dp))
            Text(
                text = label,
                style = MaterialTheme.typography.bodyLarge.copy(fontWeight = FontWeight.SemiBold),
                color = MaterialTheme.colorScheme.onSurface,
            )
        }
    }
}

@Composable
private fun PlaylistTerminalCard(
    title: String,
    body: String,
    fill: Color,
    iconTint: Color,
    onClose: () -> Unit,
) {
    Column(modifier = Modifier.fillMaxWidth()) {
        Surface(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(20.dp),
            color = fill,
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(16.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Box(
                    modifier = Modifier
                        .size(48.dp)
                        .clip(CircleShape)
                        .background(MaterialTheme.colorScheme.surface),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Warning,
                        contentDescription = null,
                        tint = iconTint,
                    )
                }
                Spacer(Modifier.height(12.dp))
                Text(
                    text = title,
                    style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold),
                    color = MaterialTheme.colorScheme.onSurface,
                    textAlign = TextAlign.Center,
                )
                Spacer(Modifier.height(4.dp))
                Text(
                    text = body,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = TextAlign.Center,
                )
            }
        }
        Spacer(Modifier.height(16.dp))
        OutlinedButton(
            onClick = onClose,
            modifier = Modifier
                .fillMaxWidth()
                .height(48.dp),
            shape = CircleShape,
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
        ) {
            Text("Close")
        }
    }
}
