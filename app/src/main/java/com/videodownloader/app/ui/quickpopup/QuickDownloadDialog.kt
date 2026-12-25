package com.videodownloader.app.ui.quickpopup

import android.content.res.Configuration
import android.view.HapticFeedbackConstants
import androidx.activity.compose.BackHandler
import androidx.compose.animation.Crossfade
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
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
import com.videodownloader.app.data.engine.DownloadRouter
import com.videodownloader.app.data.engine.RouteResult
import com.videodownloader.app.data.engine.getAudioBitrateKbps
import com.videodownloader.app.data.model.FetchResult
import com.videodownloader.app.data.model.StreamFormat
import com.videodownloader.app.data.model.StreamKind
import com.videodownloader.app.data.model.StreamSelection
import com.videodownloader.app.data.model.audioLanguagePriority
import com.videodownloader.app.data.model.pickPreferredDefaultAudio
import com.videodownloader.app.ui.components.GradientButton
import com.videodownloader.app.ui.components.PillChip
import com.videodownloader.app.ui.theme.LocalChipPalette
import com.videodownloader.app.ui.theme.ThumbnailGradient
import com.videodownloader.app.ui.theme.tabular

enum class QuickTab { VIDEO, AUDIO }

enum class SheetOrigin { SHARE, BROWSER, DETECTED, HOME }

/** Represents one selectable audio track (language / role) grouped across bitrates and containers. */
data class AudioTrackOption(
    val key: String,
    val displayName: String,
    val isOriginal: Boolean,
    val languageTag: String?,
    val streams: List<StreamFormat>,
)

data class QuickDownloadChoice(
    val selection: StreamSelection,
    val outputContainer: String,
)

/** Extracts numeric video height (e.g. 1080, 720, 360, 240, 144) or 0 if unknown. */
internal fun effectiveVideoHeight(stream: StreamFormat): Int {
    if (stream.effectiveResolutionPx > 0) return stream.effectiveResolutionPx
    val label = stream.qualityLabel.trim()
    if (label.contains("8K", ignoreCase = true)) return 4320
    if (label.contains("4K", ignoreCase = true)) return 2160
    return Regex("""(?i)(\d{3,4})p""").find(label)?.groupValues?.get(1)?.toIntOrNull() ?: 0
}

/**
 * Video list for Quick Download: Mix entries only (or best video-only fallback when no Mix exists),
 * excluding streams strictly below 360p (retaining unknown-resolution direct links and falling back
 * only if every available stream is below 360p).
 */
fun filterQuickVideoStreams(fetchResult: FetchResult): Pair<List<StreamFormat>, Boolean> {
    return if (fetchResult.mixStreams.isNotEmpty()) {
        val above360 = fetchResult.mixStreams.filter {
            val h = effectiveVideoHeight(it)
            h == 0 || h >= 360
        }
        (above360.ifEmpty { fetchResult.mixStreams.take(1) }) to false
    } else if (fetchResult.videoOnlyStreams.isNotEmpty()) {
        val above360 = fetchResult.videoOnlyStreams.filter {
            val h = effectiveVideoHeight(it)
            h == 0 || h >= 360
        }
        listOfNotNull(above360.firstOrNull() ?: fetchResult.videoOnlyStreams.firstOrNull()) to true
    } else {
        emptyList<StreamFormat>() to false
    }
}

private fun cleanQuickAudioContainer(container: String): String = when (container.lowercase()) {
    "m4a", "aac" -> "m4a"
    "webm", "opus" -> "opus"
    "mp3" -> "mp3"
    else -> container.lowercase()
}

private fun formatTrackDisplayName(rawLabel: String?, langTag: String?, isOriginal: Boolean, hasRoleSubset: Boolean): String {
    val cleanLabel = rawLabel?.trim().orEmpty()
    val formatted = when {
        cleanLabel.isNotBlank() -> cleanLabel
            .replace(Regex("""\s*\(([^)]+)\)\s*$""")) { m -> " · ${m.groupValues[1].trim()}" }
            .trim()
        !langTag.isNullOrBlank() && !langTag.equals("und", ignoreCase = true) ->
            java.util.Locale.forLanguageTag(langTag).getDisplayLanguage(java.util.Locale.ENGLISH)
                .ifBlank { langTag.uppercase() }
        else -> "Default"
    }
    return if (isOriginal && hasRoleSubset && !formatted.contains("Original", ignoreCase = true) && !formatted.contains("·")) {
        "$formatted · Original"
    } else {
        formatted
    }
}

/**
 * Groups audio-only streams by track identity (language + role) so multi-language videos show
 * one entry per track in the Quick Download "Audio track" picker.
 */
fun buildQuickAudioTrackOptions(rawAudioStreams: List<StreamFormat>): List<AudioTrackOption> {
    if (rawAudioStreams.isEmpty()) return emptyList()
    val hasDefaultSubset = rawAudioStreams.any { it.isDefaultLanguage } && rawAudioStreams.any { !it.isDefaultLanguage }

    fun trackRole(stream: StreamFormat): String {
        val label = stream.languageLabel?.lowercase().orEmpty()
        return when {
            label.contains("descriptive") -> "descriptive"
            label.contains("secondary") -> "secondary"
            label.contains("dubbed") -> "dubbed"
            else -> "main"
        }
    }

    fun trackKey(stream: StreamFormat): String {
        val normTag = stream.languageTag?.trim()?.lowercase()?.takeIf { it.isNotBlank() && it != "und" }.orEmpty()
        val role = trackRole(stream)
        if (normTag.isNotBlank()) return "$normTag|$role"
        val normLabel = stream.languageLabel?.trim()?.lowercase()
            ?.replace(Regex("""\s*\([^)]*\)\s*$"""), "")
            ?.trim()
            .orEmpty()
        return if (normLabel.isNotBlank()) "lbl:$normLabel|$role" else "default|main"
    }

    val preferredId = pickPreferredDefaultAudio(rawAudioStreams)?.id
    val grouped = rawAudioStreams.groupBy { trackKey(it) }
    val options = grouped.map { (key, streams) ->
        val sortedStreams = streams.sortedWith(
            compareByDescending<StreamFormat> { getAudioBitrateKbps(it) }
                .thenByDescending { it.estimatedSizeBytes ?: 0L }
        )
        val rep = sortedStreams.firstOrNull { it.languageLabel?.contains("Original", true) == true }
            ?: sortedStreams.firstOrNull { !it.languageLabel.isNullOrBlank() }
            ?: sortedStreams.first()
        val isOrig = streams.any {
            it.languageLabel?.contains("Original", true) == true ||
                it.languageLabel?.contains("Default", true) == true ||
                (hasDefaultSubset && it.isDefaultLanguage)
        }
        val langTag = streams.firstNotNullOfOrNull { it.languageTag?.takeIf { t -> t.isNotBlank() && t != "und" } }
        AudioTrackOption(
            key = key,
            displayName = formatTrackDisplayName(rep.languageLabel, langTag, isOrig, hasDefaultSubset),
            isOriginal = isOrig,
            languageTag = langTag,
            streams = sortedStreams,
        )
    }

    return options.sortedWith(
        compareByDescending<AudioTrackOption> { opt -> preferredId != null && opt.streams.any { it.id == preferredId } }
            .thenByDescending { it.isOriginal }
            .thenBy { opt -> opt.streams.minOfOrNull { audioLanguagePriority(it) } ?: 2 }
            .thenBy { it.displayName.lowercase() }
    )
}

fun defaultQuickAudioTrackKey(options: List<AudioTrackOption>, rawAudioStreams: List<StreamFormat>): String? {
    if (options.isEmpty()) return null
    val preferred = pickPreferredDefaultAudio(rawAudioStreams) ?: return options.first().key
    return options.firstOrNull { opt -> opt.streams.any { it.id == preferred.id } }?.key
        ?: options.first().key
}

fun formatAudioTrackSummary(selected: List<AudioTrackOption>): String = when {
    selected.isEmpty() -> ""
    selected.size == 1 -> selected.first().displayName
    else -> "${selected.first().displayName} + ${selected.size - 1} more"
}

private fun isVideoMp4Compatible(video: StreamFormat): Boolean {
    return video.container.equals("mp4", ignoreCase = true) &&
        !video.codec.contains("av1", ignoreCase = true) &&
        !video.codec.contains("av01", ignoreCase = true) &&
        !video.codec.contains("vp9", ignoreCase = true) &&
        !video.codec.contains("vp09", ignoreCase = true)
}

private fun pickBestStreamForTrack(
    track: AudioTrackOption,
    preferredContainer: String? = null,
    preferredBitrateKbps: Int? = null,
    preferMp4Audio: Boolean = false,
): StreamFormat {
    val pool = track.streams
    if (!preferredContainer.isNullOrBlank()) {
        val sameContainer = pool.filter { cleanQuickAudioContainer(it.container) == preferredContainer }
        if (sameContainer.isNotEmpty()) {
            if (preferredBitrateKbps != null && preferredBitrateKbps > 0) {
                return sameContainer.minWithOrNull(
                    compareBy<StreamFormat> { kotlin.math.abs(getAudioBitrateKbps(it) - preferredBitrateKbps) }
                        .thenByDescending { getAudioBitrateKbps(it) }
                ) ?: sameContainer.first()
            }
            return sameContainer.first()
        }
    }
    if (preferMp4Audio) {
        pool.firstOrNull { it.container.lowercase() in setOf("m4a", "aac", "mp4") }?.let { return it }
    }
    return pool.first()
}

/**
 * Builds the final [StreamSelection] and output container for Quick Download,
 * honoring single- or multi-audio track selections on both Video and Audio tabs.
 */
fun buildQuickDownloadChoice(
    activeTab: QuickTab,
    fetchResult: FetchResult,
    selectedVideo: StreamFormat?,
    selectedAudioFormat: StreamFormat?,
    selectedTrackOptions: List<AudioTrackOption>,
    defaultTrackKey: String?,
    hasNoMixFallbackVideoOnly: Boolean,
): QuickDownloadChoice? {
    return when (activeTab) {
        QuickTab.VIDEO -> {
            val video = selectedVideo ?: return null
            if (hasNoMixFallbackVideoOnly) {
                return QuickDownloadChoice(
                    selection = StreamSelection(video = video),
                    outputContainer = video.container.ifBlank { "mp4" },
                )
            }
            val userChangedTrack = selectedTrackOptions.size > 1 ||
                (selectedTrackOptions.size == 1 && defaultTrackKey != null && selectedTrackOptions.first().key != defaultTrackKey)
            if (!video.isSynthesized && !userChangedTrack) {
                return QuickDownloadChoice(
                    selection = StreamSelection(mix = video),
                    outputContainer = video.container.ifBlank { "mp4" },
                )
            }
            if (selectedTrackOptions.isEmpty()) {
                return QuickDownloadChoice(
                    selection = StreamSelection(mix = video),
                    outputContainer = video.container.ifBlank { "mp4" },
                )
            }
            val resolvedVideo: StreamFormat = if (video.isSynthesized) {
                val vidId = video.id.removePrefix("synth_").substringBefore(":::")
                fetchResult.videoOnlyStreams.firstOrNull { it.id == vidId }
                    ?: DownloadRouter.expandStreamsForSelection(StreamSelection(mix = video))
                        .firstOrNull { it.kind == StreamKind.VIDEO_ONLY }
                    ?: video
            } else {
                val h = effectiveVideoHeight(video)
                if (h > 0) {
                    val sameHeight = fetchResult.videoOnlyStreams.filter { effectiveVideoHeight(it) == h }
                    val mp4H264 = sameHeight.filter { isVideoMp4Compatible(it) }
                    (mp4H264.ifEmpty { sameHeight }).maxByOrNull { it.bitrateBps } ?: video
                } else {
                    video
                }
            }
            val singleTrackMp4 = selectedTrackOptions.size == 1 && isVideoMp4Compatible(resolvedVideo)
            val chosenAudios = selectedTrackOptions.map { opt ->
                pickBestStreamForTrack(opt, preferMp4Audio = singleTrackMp4)
            }
            val outContainer = when {
                chosenAudios.size > 1 -> "mkv"
                chosenAudios.size == 1 &&
                    isVideoMp4Compatible(resolvedVideo) &&
                    chosenAudios.first().container.lowercase() in setOf("m4a", "aac", "mp4") -> "mp4"
                else -> "mkv"
            }
            QuickDownloadChoice(
                selection = StreamSelection(video = resolvedVideo, audio = chosenAudios),
                outputContainer = outContainer,
            )
        }
        QuickTab.AUDIO -> {
            val targetFormat = selectedAudioFormat ?: return null
            val targetContainer = cleanQuickAudioContainer(targetFormat.container)
            val targetKbps = getAudioBitrateKbps(targetFormat)
            val chosenAudios = if (selectedTrackOptions.isNotEmpty()) {
                selectedTrackOptions.map { opt ->
                    pickBestStreamForTrack(
                        track = opt,
                        preferredContainer = targetContainer,
                        preferredBitrateKbps = targetKbps,
                    )
                }
            } else {
                val orig = fetchResult.audioOnlyStreams.firstOrNull { it.id == targetFormat.id } ?: targetFormat
                listOf(orig)
            }
            val outContainer = if (chosenAudios.size > 1) "mkv" else chosenAudios.first().container.ifBlank { "m4a" }
            QuickDownloadChoice(
                selection = StreamSelection(audio = chosenAudios),
                outputContainer = outContainer,
            )
        }
    }
}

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
    onDownload: (StreamSelection, String, FetchResult) -> Unit,
    onMoreOptions: (QuickTab, StreamFormat?, List<String>, FetchResult) -> Unit,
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
    onDownload: (StreamSelection, String, FetchResult) -> Unit,
    onMoreOptions: (QuickTab, StreamFormat?, List<String>, FetchResult) -> Unit,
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

    // Video tab: Mix entries only (>= 360p); if no Mix entry at all, best video-only stream labeled "Video only — no audio available" (§7)
    val (videoStreams, hasNoMixFallbackVideoOnly) = remember(fetchResult) {
        if (fetchResult == null) emptyList<StreamFormat>() to false
        else filterQuickVideoStreams(fetchResult)
    }

    // Audio tab: sorted highest bitrate first
    val rawAudioStreams = remember(fetchResult) {
        fetchResult?.audioOnlyStreams.orEmpty().sortedWith(
            compareByDescending<StreamFormat> { getAudioBitrateKbps(it) }
                .thenByDescending { it.estimatedSizeBytes ?: 0L }
        )
    }

    // Group distinct audio tracks (only shown in Quick Download when > 1 track is available)
    val audioTrackOptions = remember(rawAudioStreams) {
        buildQuickAudioTrackOptions(rawAudioStreams)
    }
    val defaultTrackKey = remember(audioTrackOptions, rawAudioStreams) {
        defaultQuickAudioTrackKey(audioTrackOptions, rawAudioStreams)
    }
    val hasMultipleAudioTracks = audioTrackOptions.size > 1

    var selectedTrackKeys by remember(audioTrackOptions, defaultTrackKey) {
        mutableStateOf(
            if (defaultTrackKey != null) listOf(defaultTrackKey) else emptyList()
        )
    }
    var showAudioTrackPicker by remember { mutableStateOf(false) }

    // Enforce single selection when Multiple Audio Tracks setting is turned off
    LaunchedEffect(multiAudioEnabled, audioTrackOptions, defaultTrackKey) {
        val validKeys = audioTrackOptions.map { it.key }.toSet()
        val filtered = selectedTrackKeys.filter { it in validKeys }
        val next = when {
            filtered.isEmpty() && defaultTrackKey != null -> listOf(defaultTrackKey)
            !multiAudioEnabled && filtered.size > 1 -> listOf(filtered.first())
            else -> filtered
        }
        if (next != selectedTrackKeys) {
            selectedTrackKeys = next
        }
    }

    val selectedTrackOptions = remember(audioTrackOptions, selectedTrackKeys) {
        val selectedSet = selectedTrackKeys.toSet()
        audioTrackOptions.filter { it.key in selectedSet }
    }
    val primarySelectedTrack = selectedTrackOptions.firstOrNull()

    val audioStreams = remember(rawAudioStreams, primarySelectedTrack) {
        val list = primarySelectedTrack?.streams ?: rawAudioStreams
        val deduped = mutableListOf<StreamFormat>()
        list.forEach { audio ->
            val cleanContainer = cleanQuickAudioContainer(audio.container)
            if (deduped.none { it.qualityLabel == audio.qualityLabel && cleanQuickAudioContainer(it.container) == cleanContainer }) {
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

    BackHandler(enabled = showAudioTrackPicker) {
        showAudioTrackPicker = false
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

        if (showAudioTrackPicker && hasMultipleAudioTracks && fetchResult != null && !isLoading) {
            InlineAudioTrackSelector(
                options = audioTrackOptions,
                selectedKeys = selectedTrackKeys,
                multiSelectEnabled = multiAudioEnabled,
                onSelectionChanged = { nextKeys ->
                    selectedTrackKeys = nextKeys
                },
                onBack = { showAudioTrackPicker = false },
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
                                    } else if (selectedTrackOptions.size > 1) {
                                        buildStreamCodecLine(stream.copy(container = "mkv"))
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
                                val audioNote = if (selectedTrackOptions.size > 1) {
                                    "Multiple audio tracks (${selectedTrackOptions.size}) selected — saved as MKV."
                                } else {
                                    val audioOutType = when (selectedAudio?.container?.lowercase()) {
                                        "opus", "webm" -> "WebM"
                                        "mp3" -> "MP3"
                                        else -> "M4A"
                                    }
                                    "Saved as $audioOutType — original quality, no conversion."
                                }
                                Text(
                                    text = audioNote,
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

        // Audio track selector row (shown on both Video & Audio tabs ONLY when > 1 track exists)
        val showAudioTrackSelector = !isLoading && fetchResult != null && hasMultipleAudioTracks &&
            !(activeTab == QuickTab.VIDEO && hasNoMixFallbackVideoOnly)
        if (showAudioTrackSelector) {
            Spacer(Modifier.height(10.dp))
            QuickAudioTrackSelectorRow(
                label = if (selectedTrackOptions.size > 1) "Audio tracks" else "Audio track",
                value = formatAudioTrackSummary(selectedTrackOptions).ifBlank {
                    audioTrackOptions.firstOrNull()?.displayName ?: "Original"
                },
                onClick = {
                    view.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                    showAudioTrackPicker = true
                },
            )
        }

        Spacer(Modifier.height(16.dp))

        // Button row: More Options (42%) + Download (58%)
        val currentSelected = if (activeTab == QuickTab.VIDEO) selectedVideo else selectedAudio
        val activeChoice = remember(
            activeTab,
            fetchResult,
            selectedVideo,
            selectedAudio,
            selectedTrackOptions,
            defaultTrackKey,
            hasNoMixFallbackVideoOnly,
        ) {
            fetchResult?.let { res ->
                buildQuickDownloadChoice(
                    activeTab = activeTab,
                    fetchResult = res,
                    selectedVideo = selectedVideo,
                    selectedAudioFormat = selectedAudio,
                    selectedTrackOptions = selectedTrackOptions,
                    defaultTrackKey = defaultTrackKey,
                    hasNoMixFallbackVideoOnly = hasNoMixFallbackVideoOnly,
                )
            }
        }
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            OutlinedButton(
                onClick = {
                    fetchResult?.let { res ->
                        val handoffAudioIds = activeChoice?.selection?.audio?.map { it.id }.orEmpty()
                        onMoreOptions(activeTab, currentSelected, handoffAudioIds, res)
                    }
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
                enabled = activeChoice != null && fetchResult != null && !isLoading,
                onClick = {
                    val choice = activeChoice
                    val res = fetchResult
                    if (choice != null && res != null) {
                        onDownload(choice.selection, choice.outputContainer, res)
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

@Composable
private fun QuickAudioTrackSelectorRow(
    label: String,
    value: String,
    onClick: () -> Unit,
) {
    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .clickable(onClick = onClick),
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.surfaceVariant,
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = label,
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(Modifier.height(2.dp))
                Text(
                    text = value,
                    style = MaterialTheme.typography.bodyLarge.copy(fontWeight = FontWeight.SemiBold),
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Icon(
                imageVector = Icons.AutoMirrored.Rounded.KeyboardArrowRight,
                contentDescription = "Change audio track",
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(22.dp),
            )
        }
    }
}

@Composable
private fun InlineAudioTrackSelector(
    options: List<AudioTrackOption>,
    selectedKeys: List<String>,
    multiSelectEnabled: Boolean,
    onSelectionChanged: (List<String>) -> Unit,
    onBack: () -> Unit,
) {
    val view = LocalView.current
    val chips = LocalChipPalette.current
    val selectedSet = selectedKeys.toSet()

    Column(modifier = Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            IconButton(
                onClick = onBack,
                modifier = Modifier
                    .size(36.dp)
                    .clip(CircleShape)
                    .background(MaterialTheme.colorScheme.surfaceVariant),
            ) {
                Icon(
                    imageVector = Icons.AutoMirrored.Rounded.ArrowBack,
                    contentDescription = "Back",
                    tint = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.size(18.dp),
                )
            }
            Spacer(Modifier.width(10.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = if (multiSelectEnabled) "Select audio tracks" else "Select audio track",
                    style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold),
                    color = MaterialTheme.colorScheme.onSurface,
                )
                Text(
                    text = if (multiSelectEnabled) {
                        "Choose one or more tracks (2+ saved as MKV)"
                    } else {
                        "Turn on Multiple Audio Tracks in Settings to select more than one"
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }

        Spacer(Modifier.height(12.dp))

        LazyColumn(
            modifier = Modifier.heightIn(max = 300.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            items(options, key = { it.key }) { option ->
                val isSelected = option.key in selectedSet
                val bestStream = option.streams.firstOrNull()
                val metaLine = buildList {
                    bestStream?.qualityLabel?.takeIf { it.isNotBlank() }?.let { add(it) }
                    bestStream?.let { add(formatAudioCodecLine(it)) }
                }.joinToString(" · ")

                Surface(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(16.dp))
                        .clickable {
                            view.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                            if (multiSelectEnabled) {
                                val next = if (isSelected) {
                                    // Keep at least one audio track selected
                                    if (selectedKeys.size > 1) selectedKeys - option.key else selectedKeys
                                } else {
                                    selectedKeys + option.key
                                }
                                onSelectionChanged(next)
                            } else {
                                onSelectionChanged(listOf(option.key))
                                onBack()
                            }
                        },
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
                        if (multiSelectEnabled) {
                            Checkbox(
                                checked = isSelected,
                                onCheckedChange = null,
                                colors = CheckboxDefaults.colors(checkedColor = MaterialTheme.colorScheme.primary),
                            )
                        } else {
                            Box(
                                modifier = Modifier
                                    .size(20.dp)
                                    .clip(CircleShape)
                                    .border(
                                        width = 2.dp,
                                        color = if (isSelected) MaterialTheme.colorScheme.primary
                                        else MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.5f),
                                        shape = CircleShape,
                                    ),
                                contentAlignment = Alignment.Center,
                            ) {
                                if (isSelected) {
                                    Box(
                                        modifier = Modifier
                                            .size(10.dp)
                                            .clip(CircleShape)
                                            .background(MaterialTheme.colorScheme.primary),
                                    )
                                }
                            }
                        }
                        Spacer(Modifier.width(12.dp))
                        Column(modifier = Modifier.weight(1f)) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text(
                                    text = option.displayName.replace(Regex("""(?i)\s*·\s*original$"""), "").trim()
                                        .ifBlank { option.displayName },
                                    style = MaterialTheme.typography.bodyLarge.copy(fontWeight = FontWeight.SemiBold),
                                    color = MaterialTheme.colorScheme.onSurface,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f, fill = false),
                                )
                                if (option.isOriginal) {
                                    Spacer(Modifier.width(6.dp))
                                    PillChip(
                                        text = "Original",
                                        backgroundColor = chips.successFill,
                                        contentColor = chips.successText,
                                    )
                                }
                            }
                            if (metaLine.isNotBlank()) {
                                Text(
                                    text = metaLine,
                                    style = MaterialTheme.typography.labelMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                    }
                }
            }
        }

        if (multiSelectEnabled) {
            Spacer(Modifier.height(14.dp))
            GradientButton(
                text = if (selectedKeys.size > 1) "Done (${selectedKeys.size} selected)" else "Done",
                height = 48.dp,
                onClick = onBack,
            )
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
