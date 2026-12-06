package com.videodownloader.app.ui.quickpopup

import android.content.res.Configuration
import android.view.HapticFeedbackConstants
import androidx.compose.animation.Crossfade
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil.compose.AsyncImage
import com.videodownloader.app.R
import com.videodownloader.app.data.engine.RouteResult
import com.videodownloader.app.data.engine.getAudioBitrateKbps
import com.videodownloader.app.data.model.FetchResult
import com.videodownloader.app.data.model.StreamFormat
import com.videodownloader.app.ui.components.GradientButton
import com.videodownloader.app.ui.components.PillChip
import com.videodownloader.app.ui.theme.LocalChipPalette
import com.videodownloader.app.ui.theme.ThumbnailGradient
import com.videodownloader.app.ui.theme.tabular

enum class QuickTab { VIDEO, AUDIO }

enum class SheetOrigin { SHARE, BROWSER, DETECTED, HOME }

/**
 * Unified Quick Download bottom sheet shared by Share, Browser, and Detected (§4.4, §4.5, §4.9, Design §7).
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun QuickDownloadSheet(
    origin: SheetOrigin,
    fetchResult: FetchResult?,
    routeError: RouteResult? = null,
    isLoading: Boolean = false,
    retryStatus: Pair<Int, Int>? = null,
    sourceUrl: String = "",
    placeholderTitle: String? = null,
    placeholderThumb: String? = null,
    sourceLabel: String? = null,
    multiAudioEnabled: Boolean = false,
    initialTab: QuickTab = QuickTab.VIDEO,
    initialSelectedStreamId: String? = null,
    isMediaOrManifestUrl: Boolean = false,
    isNewPipeBrowserEntry: Boolean = false,
    onTabChanged: (QuickTab) -> Unit = {},
    onDownload: (StreamFormat, FetchResult) -> Unit,
    onMoreOptions: (QuickTab, StreamFormat?, FetchResult) -> Unit,
    onOpenInBrowser: () -> Unit = {},
    onReloadPage: () -> Unit = {},
    onRetry: () -> Unit = {},
    onRetryWithCookies: () -> Unit = {},
    onTryDirect: () -> Unit = {},
    onCheckUpdates: () -> Unit = {},
    onDismiss: () -> Unit,
) {
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        shape = RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp),
        containerColor = MaterialTheme.colorScheme.surface,
        scrimColor = Color.Black.copy(alpha = 0.4f),
        dragHandle = {
            Box(
                modifier = Modifier
                    .padding(vertical = 10.dp)
                    .size(width = 36.dp, height = 4.dp)
                    .clip(CircleShape)
                    .background(MaterialTheme.colorScheme.outline)
            )
        },
    ) {
        QuickDownloadSheetContent(
            origin = origin,
            fetchResult = fetchResult,
            routeError = routeError,
            isLoading = isLoading,
            retryStatus = retryStatus,
            sourceUrl = sourceUrl,
            placeholderTitle = placeholderTitle,
            placeholderThumb = placeholderThumb,
            sourceLabel = sourceLabel,
            multiAudioEnabled = multiAudioEnabled,
            initialTab = initialTab,
            initialSelectedStreamId = initialSelectedStreamId,
            isMediaOrManifestUrl = isMediaOrManifestUrl,
            isNewPipeBrowserEntry = isNewPipeBrowserEntry,
            onTabChanged = onTabChanged,
            onDownload = onDownload,
            onMoreOptions = onMoreOptions,
            onOpenInBrowser = onOpenInBrowser,
            onReloadPage = onReloadPage,
            onRetry = onRetry,
            onRetryWithCookies = onRetryWithCookies,
            onTryDirect = onTryDirect,
            onCheckUpdates = onCheckUpdates,
            onDismiss = onDismiss,
        )
    }
}

@Composable
fun QuickDownloadSheetContent(
    origin: SheetOrigin,
    fetchResult: FetchResult?,
    routeError: RouteResult? = null,
    isLoading: Boolean = false,
    retryStatus: Pair<Int, Int>? = null,
    sourceUrl: String = "",
    placeholderTitle: String? = null,
    placeholderThumb: String? = null,
    sourceLabel: String? = null,
    multiAudioEnabled: Boolean = false,
    initialTab: QuickTab = QuickTab.VIDEO,
    initialSelectedStreamId: String? = null,
    isMediaOrManifestUrl: Boolean = false,
    isNewPipeBrowserEntry: Boolean = false,
    onTabChanged: (QuickTab) -> Unit = {},
    onDownload: (StreamFormat, FetchResult) -> Unit,
    onMoreOptions: (QuickTab, StreamFormat?, FetchResult) -> Unit,
    onOpenInBrowser: () -> Unit = {},
    onReloadPage: () -> Unit = {},
    onRetry: () -> Unit = {},
    onRetryWithCookies: () -> Unit = {},
    onTryDirect: () -> Unit = {},
    onCheckUpdates: () -> Unit = {},
    onDismiss: () -> Unit,
) {
    val view = LocalView.current
    val isLandscape = LocalConfiguration.current.orientation == Configuration.ORIENTATION_LANDSCAPE

    var activeTab by remember(initialTab) { mutableStateOf(initialTab) }

    // Video tab: Mix entries only; if no Mix entry at all, best video-only stream labeled "Video only — no audio available" (§7)
    val videoStreams = remember(fetchResult) {
        if (fetchResult == null) emptyList()
        else if (fetchResult.mixStreams.isNotEmpty()) fetchResult.mixStreams
        else listOfNotNull(fetchResult.videoOnlyStreams.firstOrNull())
    }
    val hasNoMixFallbackVideoOnly = fetchResult != null && fetchResult.mixStreams.isEmpty() && videoStreams.isNotEmpty()

    // Audio tab: sorted highest bitrate first
    val rawAudioStreams = remember(fetchResult) {
        fetchResult?.audioOnlyStreams.orEmpty().sortedWith(
            compareByDescending<StreamFormat> { getAudioBitrateKbps(it) }
                .thenByDescending { it.estimatedSizeBytes ?: 0L }
        )
    }

    // Distinct audio languages when Multiple Audio Tracks is on (§7)
    val availableAudioLanguages = remember(rawAudioStreams, multiAudioEnabled) {
        if (!multiAudioEnabled) emptyList()
        else rawAudioStreams.mapNotNull { lang ->
            val tag = lang.languageTag ?: return@mapNotNull null
            tag to (lang.languageLabel ?: tag)
        }.distinctBy { it.first }
    }

    var selectedLanguageTag by remember(availableAudioLanguages) {
        mutableStateOf(availableAudioLanguages.firstOrNull()?.first)
    }

    val audioStreams = remember(rawAudioStreams, selectedLanguageTag, availableAudioLanguages) {
        val list = if (availableAudioLanguages.size > 1 && selectedLanguageTag != null) {
            rawAudioStreams.filter { it.languageTag == selectedLanguageTag }
        } else {
            rawAudioStreams
        }
        val deduped = mutableListOf<StreamFormat>()
        list.forEach { audio ->
            val cleanContainer = when (audio.container.lowercase()) {
                "m4a", "aac" -> "m4a"
                "webm", "opus" -> "opus"
                "mp3" -> "mp3"
                else -> audio.container
            }
            if (deduped.none { it.qualityLabel == audio.qualityLabel && it.container.equals(cleanContainer, true) }) {
                deduped += audio.copy(container = cleanContainer)
            }
        }
        deduped
    }

    var selectedVideo by remember(videoStreams, initialSelectedStreamId) {
        mutableStateOf(
            videoStreams.firstOrNull { it.id == initialSelectedStreamId } ?: videoStreams.firstOrNull()
        )
    }
    var selectedAudio by remember(audioStreams, initialSelectedStreamId) {
        mutableStateOf(
            audioStreams.firstOrNull { it.id == initialSelectedStreamId } ?: audioStreams.firstOrNull()
        )
    }

    // Stay on Video tab if no audio-only streams exist; if no video streams exist, switch to Audio
    LaunchedEffect(videoStreams, rawAudioStreams) {
        if (fetchResult != null) {
            if (videoStreams.isEmpty() && rawAudioStreams.isNotEmpty()) {
                activeTab = QuickTab.AUDIO
            } else if (rawAudioStreams.isEmpty() && activeTab == QuickTab.AUDIO) {
                activeTab = QuickTab.VIDEO
            }
        }
    }

    val displaySource = sourceLabel?.takeIf { it.isNotBlank() } ?: remember(fetchResult?.sourceUrl, sourceUrl) {
        val url = fetchResult?.sourceUrl ?: sourceUrl
        val host = runCatching { android.net.Uri.parse(url).host }.getOrNull()
        if (!host.isNullOrBlank()) "from $host" else "from link"
    }

    val displayTitle = fetchResult?.pageTitle?.takeIf { it.isNotBlank() }
        ?: placeholderTitle?.takeIf { it.isNotBlank() }
        ?: sourceUrl.removePrefix("https://").removePrefix("http://").ifBlank { "Video" }

    val displayThumb = fetchResult?.thumbnailUrl?.takeIf { it.isNotBlank() } ?: placeholderThumb

    @Composable
    fun HeaderSection() {
        Column(modifier = Modifier.fillMaxWidth()) {
            Text(
                text = "Quick Download",
                style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold),
                color = MaterialTheme.colorScheme.primary,
            )
            Spacer(Modifier.height(8.dp))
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
                    if (!displayThumb.isNullOrEmpty()) {
                        AsyncImage(
                            model = displayThumb,
                            contentDescription = null,
                            contentScale = ContentScale.Crop,
                            modifier = Modifier.fillMaxSize(),
                        )
                    }
                    Box(
                        modifier = Modifier
                            .size(22.dp)
                            .clip(CircleShape)
                            .background(Color.White.copy(alpha = 0.9f)),
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.PlayArrow,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(14.dp),
                        )
                    }
                }

                Spacer(Modifier.width(12.dp))

                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = displayTitle,
                        style = MaterialTheme.typography.bodyLarge.copy(fontWeight = FontWeight.SemiBold),
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = if (isLoading && fetchResult == null) 1 else 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Spacer(Modifier.height(2.dp))
                    Text(
                        text = displaySource,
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
        }
    }

    @Composable
    fun BodySection() {
        val showErrorCard = routeError != null && fetchResult == null && !isLoading
        if (showErrorCard) {
            QuickDownloadErrorSection(
                origin = origin,
                routeError = routeError!!,
                isMediaOrManifestUrl = isMediaOrManifestUrl,
                isNewPipeBrowserEntry = isNewPipeBrowserEntry,
                onOpenInBrowser = onOpenInBrowser,
                onReloadPage = onReloadPage,
                onRetry = onRetry,
                onRetryWithCookies = onRetryWithCookies,
                onTryDirect = onTryDirect,
                onCheckUpdates = onCheckUpdates,
                onClose = onDismiss,
            )
            return
        }

        val audioAvailable = rawAudioStreams.isNotEmpty() || fetchResult == null

        // Segmented Control: Video | Audio (44 dp high, fully rounded)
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
                val isVideo = activeTab == QuickTab.VIDEO
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxHeight()
                        .clip(CircleShape)
                        .then(
                            if (isVideo) Modifier.background(MaterialTheme.colorScheme.primaryContainer)
                            else Modifier
                        )
                        .clickable(enabled = fetchResult != null) {
                            activeTab = QuickTab.VIDEO
                            onTabChanged(QuickTab.VIDEO)
                        },
                    contentAlignment = Alignment.Center,
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(
                            imageVector = Icons.Rounded.Movie,
                            contentDescription = null,
                            tint = if (isVideo) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(18.dp),
                        )
                        Spacer(Modifier.width(6.dp))
                        Text(
                            text = "Video",
                            style = MaterialTheme.typography.labelLarge,
                            color = if (isVideo) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }

                val isAudio = activeTab == QuickTab.AUDIO
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxHeight()
                        .clip(CircleShape)
                        .alpha(if (audioAvailable) 1f else 0.38f)
                        .then(
                            if (isAudio) Modifier.background(MaterialTheme.colorScheme.primaryContainer)
                            else Modifier
                        )
                        .clickable(enabled = fetchResult != null && audioAvailable) {
                            activeTab = QuickTab.AUDIO
                            onTabChanged(QuickTab.AUDIO)
                        },
                    contentAlignment = Alignment.Center,
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(
                            imageVector = Icons.Rounded.MusicNote,
                            contentDescription = null,
                            tint = if (isAudio) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(18.dp),
                        )
                        Spacer(Modifier.width(6.dp))
                        Text(
                            text = "Audio",
                            style = MaterialTheme.typography.labelLarge,
                            color = if (isAudio) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
        }

        Spacer(Modifier.height(14.dp))

        if (isLoading || fetchResult == null) {
            // Loading state (§7): Three shimmer rows + "Fetching formats..." or "Retrying (1 of 2)..."
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                repeat(3) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(58.dp)
                            .clip(RoundedCornerShape(16.dp))
                            .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.65f))
                    )
                }
                Spacer(Modifier.height(4.dp))
                val loadingText = if (retryStatus != null) {
                    "Retrying (${retryStatus.first} of ${retryStatus.second})..."
                } else {
                    "Fetching formats..."
                }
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
                        text = loadingText,
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        } else {
            Crossfade(
                targetState = activeTab,
                animationSpec = tween(150),
                label = "quick_tab_fade"
            ) { tab ->
                when (tab) {
                    QuickTab.VIDEO -> {
                        if (videoStreams.isEmpty()) {
                            Text(
                                text = "No video streams available for this link.",
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.padding(vertical = 16.dp),
                            )
                        } else {
                            LazyColumn(
                                modifier = Modifier.heightIn(max = 260.dp),
                                verticalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                items(videoStreams.size, key = { idx -> "${videoStreams[idx].id}_$idx" }) { idx ->
                                    val stream = videoStreams[idx]
                                    val isSelected = stream.id == selectedVideo?.id
                                    val isTop = stream == videoStreams.firstOrNull()
                                    val subtitleText = if (hasNoMixFallbackVideoOnly) {
                                        "Video only — no audio available"
                                    } else {
                                        buildStreamCodecLine(stream)
                                    }
                                    QuickStreamRow(
                                        title = stream.qualityLabel,
                                        subtitle = subtitleText,
                                        sizeText = formatStreamSize(stream.estimatedSizeBytes),
                                        isSelected = isSelected,
                                        isBest = isTop,
                                        isAutoMerged = stream.isSynthesized,
                                        onClick = {
                                            view.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                                            selectedVideo = stream
                                        },
                                    )
                                }
                            }
                        }
                    }

                    QuickTab.AUDIO -> {
                        if (rawAudioStreams.isEmpty()) {
                            Text(
                                text = "No audio-only stream available for this link.",
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.padding(vertical = 16.dp),
                            )
                        } else {
                            Column {
                                if (availableAudioLanguages.size > 1) {
                                    Row(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .horizontalScroll(rememberScrollState())
                                            .padding(bottom = 8.dp),
                                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                                    ) {
                                        availableAudioLanguages.forEach { (tag, label) ->
                                            FilterChip(
                                                selected = selectedLanguageTag == tag,
                                                onClick = {
                                                    selectedLanguageTag = tag
                                                    selectedAudio = rawAudioStreams.firstOrNull { it.languageTag == tag }
                                                },
                                                label = { Text(label) }
                                            )
                                        }
                                    }
                                }

                                LazyColumn(
                                    modifier = Modifier.heightIn(max = 220.dp),
                                    verticalArrangement = Arrangement.spacedBy(8.dp),
                                ) {
                                    items(audioStreams.size, key = { idx -> "${audioStreams[idx].id}_$idx" }) { idx ->
                                        val stream = audioStreams[idx]
                                        val isSelected = stream.id == selectedAudio?.id
                                        val isTop = stream == audioStreams.firstOrNull()
                                        val containerLabel = formatAudioCodecLine(stream)
                                        QuickStreamRow(
                                            title = stream.qualityLabel,
                                            subtitle = containerLabel,
                                            sizeText = formatStreamSize(stream.estimatedSizeBytes),
                                            isSelected = isSelected,
                                            isBest = isTop,
                                            isAutoMerged = false,
                                            onClick = {
                                                view.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                                                selectedAudio = stream
                                            },
                                        )
                                    }
                                }

                                Spacer(Modifier.height(8.dp))
                                val audioOutType = when (selectedAudio?.container?.lowercase()) {
                                    "opus", "webm" -> "WebM"
                                    "mp3" -> "MP3"
                                    else -> "M4A"
                                }
                                Text(
                                    text = "Saved as $audioOutType — original quality, no conversion.",
                                    style = MaterialTheme.typography.labelMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.padding(start = 4.dp),
                                )
                            }
                        }
                    }
                }
            }
        }

        Spacer(Modifier.height(18.dp))

        // Button row: More Options (40%) + Download (60%)
        val currentSelected = if (activeTab == QuickTab.VIDEO) selectedVideo else selectedAudio
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            OutlinedButton(
                onClick = {
                    fetchResult?.let { onMoreOptions(activeTab, currentSelected, it) }
                },
                enabled = fetchResult != null && !isLoading,
                modifier = Modifier
                    .weight(0.42f)
                    .height(52.dp),
                shape = CircleShape,
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
                colors = ButtonDefaults.outlinedButtonColors(
                    contentColor = MaterialTheme.colorScheme.primary,
                ),
            ) {
                Text(
                    text = stringResource(R.string.action_more_options),
                    style = MaterialTheme.typography.labelLarge,
                    maxLines = 1,
                )
            }

            GradientButton(
                text = stringResource(R.string.action_download),
                icon = Icons.Rounded.Download,
                height = 52.dp,
                enabled = currentSelected != null && fetchResult != null && !isLoading,
                onClick = {
                    if (currentSelected != null && fetchResult != null) {
                        onDownload(currentSelected, fetchResult)
                    }
                },
                modifier = Modifier.weight(0.58f),
            )
        }
    }

    if (isLandscape) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 20.dp)
                .padding(bottom = 16.dp)
                .navigationBarsPadding(),
            horizontalArrangement = Arrangement.spacedBy(20.dp),
        ) {
            Column(modifier = Modifier.weight(0.45f)) {
                HeaderSection()
            }
            Column(modifier = Modifier.weight(0.55f)) {
                BodySection()
            }
        }
    } else {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 20.dp)
                .padding(bottom = 16.dp)
                .navigationBarsPadding(),
        ) {
            HeaderSection()
            Spacer(Modifier.height(16.dp))
            BodySection()
        }
    }
}

@Composable
fun QuickDownloadErrorSection(
    origin: SheetOrigin,
    routeError: RouteResult,
    isMediaOrManifestUrl: Boolean = false,
    isNewPipeBrowserEntry: Boolean = false,
    onOpenInBrowser: () -> Unit = {},
    onReloadPage: () -> Unit = {},
    onRetry: () -> Unit,
    onRetryWithCookies: () -> Unit = {},
    onTryDirect: () -> Unit = {},
    onCheckUpdates: () -> Unit = {},
    onClose: () -> Unit,
) {
    val chips = LocalChipPalette.current
    val showBrowserButton = when (origin) {
        SheetOrigin.SHARE -> !isMediaOrManifestUrl && routeError !is RouteResult.NoInternet
        SheetOrigin.DETECTED -> true
        SheetOrigin.BROWSER -> routeError is RouteResult.ExpiredLink
        SheetOrigin.HOME -> !isMediaOrManifestUrl && routeError !is RouteResult.NoInternet
    }

    val browserHint = "Open the page in the browser and play the video. VidGrab will catch it."

    val title: String
    val body: String?
    when (routeError) {
        is RouteResult.EmptyFormatList -> {
            title = "No downloadable streams found"
            body = if (showBrowserButton && origin != SheetOrigin.BROWSER) browserHint else null
        }
        is RouteResult.ExtractorError -> {
            title = "Couldn't read this video"
            body = buildString {
                append(routeError.rawMessage)
                if (showBrowserButton && origin != SheetOrigin.BROWSER) {
                    append("\n\n")
                    append(browserHint)
                }
            }
        }
        is RouteResult.PermanentError -> {
            title = "Can't download this video"
            body = buildString {
                append(routeError.rawMessage)
                if (showBrowserButton && origin != SheetOrigin.BROWSER) {
                    append("\n\n")
                    append(browserHint)
                }
            }
        }
        is RouteResult.ExpiredLink -> {
            title = "Can't download this video"
            body = buildString {
                append(routeError.rawMessage)
                if (origin == SheetOrigin.DETECTED) {
                    append("\n\n")
                    append(browserHint)
                } else if (origin == SheetOrigin.BROWSER) {
                    append("\n\nThis stream link expired. Reload the page to catch a fresh link.")
                }
            }
        }
        is RouteResult.UnrecognizedLink -> {
            title = "Couldn't recognize this link"
            body = if (showBrowserButton && origin != SheetOrigin.BROWSER) browserHint else null
        }
        is RouteResult.NoInternet -> {
            title = "No internet connection"
            body = "Check your connection and try again."
        }
        else -> {
            title = "Couldn't read this video"
            body = null
        }
    }

    // Error Card (Design §7)
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(20.dp),
        color = chips.errorFill,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            horizontalAlignment = Alignment.Start,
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
                    tint = chips.errorText,
                    modifier = Modifier.size(24.dp),
                )
            }
            Spacer(Modifier.height(12.dp))
            Text(
                text = title,
                style = MaterialTheme.typography.bodyLarge.copy(fontWeight = FontWeight.Bold),
                color = MaterialTheme.colorScheme.onSurface,
            )
            if (!body.isNullOrBlank()) {
                Spacer(Modifier.height(6.dp))
                Text(
                    text = body,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }

    Spacer(Modifier.height(16.dp))

    // Primary button (if applicable)
    when {
        routeError is RouteResult.NoInternet -> {
            GradientButton(
                text = "Retry",
                icon = Icons.Rounded.Refresh,
                height = 52.dp,
                onClick = onRetry,
            )
            Spacer(Modifier.height(12.dp))
        }
        origin == SheetOrigin.BROWSER && routeError is RouteResult.ExpiredLink -> {
            GradientButton(
                text = "Reload page",
                icon = Icons.Rounded.Refresh,
                height = 52.dp,
                onClick = onReloadPage,
            )
            Spacer(Modifier.height(12.dp))
        }
        showBrowserButton -> {
            val label = if (origin == SheetOrigin.DETECTED) "Open page in browser" else "Open in Internal Browser"
            GradientButton(
                text = label,
                icon = Icons.Rounded.Public,
                height = 52.dp,
                onClick = onOpenInBrowser,
            )
            Spacer(Modifier.height(12.dp))
        }
    }

    // Secondary buttons row (1 full width, or 2 side by side)
    val showCookiesBtn = isNewPipeBrowserEntry &&
        routeError is RouteResult.PermanentError &&
        routeError.isSignInOrAgeGate

    when {
        routeError is RouteResult.ExtractorError -> {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                OutlinedButton(
                    onClick = onRetry,
                    modifier = Modifier
                        .weight(1f)
                        .height(48.dp),
                    shape = CircleShape,
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
                ) {
                    Text("Retry", style = MaterialTheme.typography.labelLarge)
                }
                OutlinedButton(
                    onClick = onCheckUpdates,
                    modifier = Modifier
                        .weight(1f)
                        .height(48.dp),
                    shape = CircleShape,
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
                ) {
                    Text("Check for updates", style = MaterialTheme.typography.labelLarge)
                }
            }
        }
        routeError is RouteResult.UnrecognizedLink -> {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                OutlinedButton(
                    onClick = onTryDirect,
                    modifier = Modifier
                        .weight(1f)
                        .height(48.dp),
                    shape = CircleShape,
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
                ) {
                    Text("Try anyway as direct download", maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                OutlinedButton(
                    onClick = onClose,
                    modifier = Modifier
                        .weight(1f)
                        .height(48.dp),
                    shape = CircleShape,
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
                ) {
                    Text("Close")
                }
            }
        }
        showCookiesBtn -> {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                OutlinedButton(
                    onClick = onRetryWithCookies,
                    modifier = Modifier
                        .weight(1f)
                        .height(48.dp),
                    shape = CircleShape,
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
                ) {
                    Text("Retry with browser cookies", maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                OutlinedButton(
                    onClick = onClose,
                    modifier = Modifier
                        .weight(1f)
                        .height(48.dp),
                    shape = CircleShape,
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
                ) {
                    Text("Close")
                }
            }
        }
        else -> {
            OutlinedButton(
                onClick = onClose,
                modifier = Modifier
                    .fillMaxWidth()
                    .height(48.dp),
                shape = CircleShape,
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
            ) {
                Text("Close", style = MaterialTheme.typography.labelLarge)
            }
        }
    }
}

/**
 * Individual stream option row matching Design Spec §7 & PNGs.
 */
@Composable
private fun QuickStreamRow(
    title: String,
    subtitle: String,
    sizeText: String,
    isSelected: Boolean,
    isBest: Boolean,
    isAutoMerged: Boolean,
    onClick: () -> Unit,
) {
    val chips = LocalChipPalette.current
    val cleanTitle = remember(title) {
        title.replace(Regex("""(?i)\s*\(auto-merged\)"""), "").trim()
    }
    val a11y = "$cleanTitle, $subtitle, $sizeText" + if (isSelected) ", selected" else ""

    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .semantics(mergeDescendants = true) { contentDescription = a11y }
            .clickable(onClick = onClick),
        shape = RoundedCornerShape(16.dp),
        color = if (isSelected) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceVariant,
        border = BorderStroke(
            width = if (isSelected) 1.5.dp else 1.dp,
            color = if (isSelected) MaterialTheme.colorScheme.primary else Color.Transparent,
        ),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(
                modifier = Modifier
                    .size(20.dp)
                    .clip(CircleShape)
                    .border(
                        width = 2.dp,
                        color = if (isSelected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.5f),
                        shape = CircleShape,
                    ),
                contentAlignment = Alignment.Center,
            ) {
                if (isSelected) {
                    Box(
                        modifier = Modifier
                            .size(10.dp)
                            .clip(CircleShape)
                            .background(MaterialTheme.colorScheme.primary)
                    )
                }
            }

            Spacer(Modifier.width(12.dp))

            Column(modifier = Modifier.weight(1f)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        text = cleanTitle,
                        style = MaterialTheme.typography.bodyLarge.copy(fontWeight = FontWeight.SemiBold),
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                    if (isBest) {
                        Spacer(Modifier.width(6.dp))
                        PillChip(
                            text = "Best",
                            backgroundColor = chips.successFill,
                            contentColor = chips.successText,
                        )
                    }
                }
                Spacer(Modifier.height(2.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        text = subtitle,
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    if (isAutoMerged) {
                        Spacer(Modifier.width(6.dp))
                        PillChip(
                            text = "Auto-merged",
                            backgroundColor = chips.primaryFill,
                            contentColor = chips.primaryText,
                        )
                    }
                }
            }

            if (sizeText.isNotEmpty()) {
                Text(
                    text = sizeText,
                    style = MaterialTheme.typography.labelLarge.tabular().copy(fontWeight = FontWeight.SemiBold),
                    color = MaterialTheme.colorScheme.onSurface,
                )
            }
        }
    }
}

private fun buildStreamCodecLine(stream: StreamFormat): String {
    val cont = stream.container.uppercase().ifBlank { "MP4" }
    val c = stream.codec.trim()
    return when {
        c.isBlank() || c == "- / -" || c == "-" -> "$cont · H.264"
        c.contains("·") -> "$cont · $c"
        else -> "$cont · ${c.replace("/", "·").trim()}"
    }
}

private fun formatAudioCodecLine(stream: StreamFormat): String {
    return when (stream.container.lowercase()) {
        "m4a", "aac" -> "M4A · AAC"
        "opus", "webm" -> "WebM · OPUS"
        "mp3" -> "MP3"
        else -> "${stream.container.uppercase()} · ${stream.codec}"
    }
}

private fun formatStreamSize(bytes: Long?): String {
    if (bytes == null || bytes <= 0L) return ""
    return if (bytes >= 1024L * 1024L * 1024L) {
        "~%.1f GB".format(java.util.Locale.US, bytes / (1024.0 * 1024.0 * 1024.0))
    } else {
        "~%.1f MB".format(java.util.Locale.US, bytes / (1024.0 * 1024.0))
    }
}
