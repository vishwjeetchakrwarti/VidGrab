package com.videodownloader.app.ui.fetchresults

import android.content.res.Configuration
import android.net.Uri
import android.view.HapticFeedbackConstants
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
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
import androidx.lifecycle.viewmodel.compose.viewModel
import coil.compose.AsyncImage
import androidx.compose.material.icons.rounded.ContentCut
import androidx.compose.material3.RadioButton
import androidx.compose.material3.RadioButtonDefaults
import com.videodownloader.app.R
import com.videodownloader.app.data.engine.DownloadRouter
import com.videodownloader.app.data.model.AppSettings
import com.videodownloader.app.data.model.FetchResult
import com.videodownloader.app.data.model.SponsorBlockFetchChoice
import com.videodownloader.app.data.model.StreamFormat
import com.videodownloader.app.ui.components.GradientButton
import com.videodownloader.app.ui.components.PillChip
import com.videodownloader.app.ui.components.rememberDownloadStarter
import com.videodownloader.app.ui.theme.LocalChipPalette
import com.videodownloader.app.ui.theme.ThumbnailGradient
import com.videodownloader.app.ui.theme.tabular
import com.videodownloader.app.util.currentApp
import kotlinx.coroutines.launch

@Composable
fun FetchResultsScreen(
    fetchId: String,
    onDownloadStarted: () -> Unit,
    onBack: (() -> Unit)? = null,
) {
    val app = currentApp()
    val viewModel: FetchResultsViewModel = viewModel()
    val state by viewModel.uiState.collectAsState()
    val settings by app.settingsRepository.settingsFlow.collectAsState(initial = AppSettings())
    val snackbarHostState = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()
    val isLandscape = LocalConfiguration.current.orientation == Configuration.ORIENTATION_LANDSCAPE

    val startDownload = rememberDownloadStarter(
        snackbarHostState = snackbarHostState,
        onEnqueued = {
            app.emitSnackbar("Added to downloads")
            onDownloadStarted()
        }
    )

    LaunchedEffect(fetchId, settings.multiAudioTrackEnabled) {
        app.fetchResultCache[fetchId]?.let { handoff ->
            viewModel.load(handoff, settings.multiAudioTrackEnabled)
        }
    }

    val result = state.result
    if (result == null) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(MaterialTheme.colorScheme.background),
            contentAlignment = Alignment.Center,
        ) {
            CircularProgressIndicator(color = MaterialTheme.colorScheme.primary, strokeWidth = 3.dp)
        }
        return
    }

    var mixExpanded by rememberSaveable { mutableStateOf(!state.startWithAudioExpanded && !state.startWithVideoExpanded) }
    var videoExpanded by rememberSaveable { mutableStateOf(state.startWithVideoExpanded) }
    var audioExpanded by rememberSaveable { mutableStateOf(state.startWithAudioExpanded) }
    var subsExpanded by rememberSaveable { mutableStateOf(false) }

    val isMixSelected = state.selection.mix != null
    val isSeparateSelected = state.selection.video != null || state.selection.audio.isNotEmpty()

    val mixNote = remember(state.selection.mix) {
        state.selection.mix?.qualityLabel?.replace(Regex("""(?i)\s*\(auto-merged\)"""), "")?.trim()
    }
    val vidNote = remember(state.selection.video) {
        state.selection.video?.let { "${it.qualityLabel} ${getVideoFamily(it)}" }
    }
    val audNote = remember(state.selection.audio) {
        when {
            state.selection.audio.size > 1 -> "${state.selection.audio.size} tracks"
            else -> state.selection.audio.firstOrNull()?.let { "${it.qualityLabel} ${getAudioFamily(it)}" }
        }
    }

    var selectedVideoFilter by remember { mutableStateOf("ALL") }
    val videoFilters = remember(result.videoOnlyStreams) {
        val families = listOf("AVC", "VP9", "AV01").filter { fam ->
            result.videoOnlyStreams.any { getVideoFamily(it) == fam }
        }
        val otherFamilies = result.videoOnlyStreams.map { getVideoFamily(it) }.distinct()
            .filter { it !in listOf("AVC", "VP9", "AV01") }
        listOf("ALL") + families + otherFamilies
    }
    val filteredVideoStreams = remember(result.videoOnlyStreams, selectedVideoFilter) {
        if (selectedVideoFilter == "ALL") result.videoOnlyStreams
        else result.videoOnlyStreams.filter { getVideoFamily(it) == selectedVideoFilter }
    }

    var selectedAudioFilter by remember { mutableStateOf("ALL") }
    val audioFilters = remember(result.audioOnlyStreams) {
        val families = listOf("OPUS", "M4A").filter { fam ->
            result.audioOnlyStreams.any { getAudioFamily(it) == fam }
        }
        val otherFamilies = result.audioOnlyStreams.map { getAudioFamily(it) }.distinct()
            .filter { it !in listOf("OPUS", "M4A") }
        listOf("ALL") + families + otherFamilies
    }
    val filteredAudioStreams = remember(result.audioOnlyStreams, selectedAudioFilter) {
        if (selectedAudioFilter == "ALL") result.audioOnlyStreams
        else result.audioOnlyStreams.filter { getAudioFamily(it) == selectedAudioFilter }
    }

    val sourceLabel = remember(result.sourceUrl) { resolveSourceBadge(result.sourceUrl) }

    Scaffold(
        contentWindowInsets = WindowInsets(0, 0, 0, 0),
        snackbarHost = { SnackbarHost(snackbarHostState) }
    ) { innerPadding ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .statusBarsPadding()
                .navigationBarsPadding()
                .padding(innerPadding)
                .background(MaterialTheme.colorScheme.background),
        ) {
            Column(modifier = Modifier.fillMaxSize()) {
                // Top Bar
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    if (onBack != null) {
                        IconButton(
                            onClick = onBack,
                            modifier = Modifier
                                .size(48.dp)
                                .clip(CircleShape)
                                .background(MaterialTheme.colorScheme.surface)
                                .border(1.dp, MaterialTheme.colorScheme.outline, CircleShape),
                        ) {
                            Icon(
                                imageVector = Icons.AutoMirrored.Rounded.ArrowBack,
                                contentDescription = "Back",
                                tint = MaterialTheme.colorScheme.onSurface,
                                modifier = Modifier.size(20.dp),
                            )
                        }
                        Spacer(Modifier.width(12.dp))
                    }
                    Text(
                        text = "Fetch Results",
                        style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold),
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                }

                if (isLandscape) {
                    // Design §13: two-column layout in landscape (preview left, blocks right)
                    Row(
                        modifier = Modifier
                            .weight(1f)
                            .padding(horizontal = 16.dp),
                        horizontalArrangement = Arrangement.spacedBy(16.dp),
                    ) {
                        Column(
                            modifier = Modifier
                                .weight(0.4f)
                                .padding(bottom = 100.dp)
                        ) {
                            PreviewHeaderCard(
                                result = result,
                                sourceLabel = sourceLabel,
                                isLandscape = true,
                                playlistVideoIndex = state.playlistVideoIndex,
                                playlistTotalCount = state.playlistTotalCount,
                            )
                            PlaylistFallbackBanner(state.playlistFallbackNotice)
                        }
                        LazyColumn(
                            modifier = Modifier.weight(0.6f),
                            verticalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            fetchBlocksItems(
                                result = result,
                                state = state,
                                mixExpanded = mixExpanded,
                                onToggleMix = { mixExpanded = !mixExpanded },
                                videoExpanded = videoExpanded,
                                onToggleVideo = { videoExpanded = !videoExpanded },
                                audioExpanded = audioExpanded,
                                onToggleAudio = { audioExpanded = !audioExpanded },
                                subsExpanded = subsExpanded,
                                onToggleSubs = { subsExpanded = !subsExpanded },
                                isMixSelected = isMixSelected,
                                isSeparateSelected = isSeparateSelected,
                                mixNote = mixNote,
                                vidNote = vidNote,
                                audNote = audNote,
                                videoFilters = videoFilters,
                                selectedVideoFilter = selectedVideoFilter,
                                onSelectVideoFilter = { selectedVideoFilter = it },
                                filteredVideoStreams = filteredVideoStreams,
                                audioFilters = audioFilters,
                                selectedAudioFilter = selectedAudioFilter,
                                onSelectAudioFilter = { selectedAudioFilter = it },
                                filteredAudioStreams = filteredAudioStreams,
                                settings = settings,
                                viewModel = viewModel,
                            )
                            item { Spacer(Modifier.height(100.dp)) }
                        }
                    }
                } else {
                    LazyColumn(
                        modifier = Modifier
                            .weight(1f)
                            .padding(horizontal = 16.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        item {
                            PreviewHeaderCard(
                                result = result,
                                sourceLabel = sourceLabel,
                                isLandscape = false,
                                playlistVideoIndex = state.playlistVideoIndex,
                                playlistTotalCount = state.playlistTotalCount,
                            )
                        }
                        if (!state.playlistFallbackNotice.isNullOrBlank()) {
                            item {
                                PlaylistFallbackBanner(state.playlistFallbackNotice)
                            }
                        }
                        fetchBlocksItems(
                            result = result,
                            state = state,
                            mixExpanded = mixExpanded,
                            onToggleMix = { mixExpanded = !mixExpanded },
                            videoExpanded = videoExpanded,
                            onToggleVideo = { videoExpanded = !videoExpanded },
                            audioExpanded = audioExpanded,
                            onToggleAudio = { audioExpanded = !audioExpanded },
                            subsExpanded = subsExpanded,
                            onToggleSubs = { subsExpanded = !subsExpanded },
                            isMixSelected = isMixSelected,
                            isSeparateSelected = isSeparateSelected,
                            mixNote = mixNote,
                            vidNote = vidNote,
                            audNote = audNote,
                            videoFilters = videoFilters,
                            selectedVideoFilter = selectedVideoFilter,
                            onSelectVideoFilter = { selectedVideoFilter = it },
                            filteredVideoStreams = filteredVideoStreams,
                            audioFilters = audioFilters,
                            selectedAudioFilter = selectedAudioFilter,
                            onSelectAudioFilter = { selectedAudioFilter = it },
                            filteredAudioStreams = filteredAudioStreams,
                            settings = settings,
                            viewModel = viewModel,
                        )
                        item { Spacer(Modifier.height(108.dp)) }
                    }
                }
            }

            // Sticky Bottom Bar (§6)
            Surface(
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .fillMaxWidth()
                    .shadow(elevation = 12.dp, ambientColor = Color(0x1414121F), spotColor = Color(0x1F14121F)),
                color = MaterialTheme.colorScheme.surface.copy(alpha = 0.94f),
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 12.dp)
                        .navigationBarsPadding(),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    val containerLabel = viewModel.pickContainer(state.selection).uppercase()
                    val summaryText = remember(state.selection, containerLabel) {
                        when {
                            state.selection.mix != null -> {
                                val mix = state.selection.mix!!
                                val cleanQ = mix.qualityLabel.replace(Regex("""(?i)\s*\(auto-merged\)"""), "").trim()
                                val sizeStr = mix.estimatedSizeBytes?.let { " · ~%.1f MB".format(it / 1024.0 / 1024.0) } ?: ""
                                "$cleanQ · $containerLabel$sizeStr"
                            }
                            state.selection.audio.size > 1 -> {
                                val vPart = state.selection.video?.let { "Video ${it.qualityLabel} + " } ?: ""
                                "${vPart}$containerLabel · ${state.selection.audio.size} audio tracks"
                            }
                            state.selection.video != null && state.selection.audio.isNotEmpty() -> {
                                val v = state.selection.video!!
                                val a = state.selection.audio.first()
                                val combined = if (v.estimatedSizeBytes != null && a.estimatedSizeBytes != null) {
                                    " · ~%.1f MB".format((v.estimatedSizeBytes + a.estimatedSizeBytes) / 1024.0 / 1024.0)
                                } else ""
                                "Video ${v.qualityLabel} + Audio ${a.qualityLabel} · $containerLabel$combined"
                            }
                            state.selection.video != null -> {
                                val v = state.selection.video!!
                                val sizeStr = v.estimatedSizeBytes?.let { " · ~%.1f MB".format(it / 1024.0 / 1024.0) } ?: ""
                                "Video ${v.qualityLabel} · $containerLabel$sizeStr"
                            }
                            state.selection.audio.isNotEmpty() -> {
                                val a = state.selection.audio.first()
                                val sizeStr = a.estimatedSizeBytes?.let { " · ~%.1f MB".format(it / 1024.0 / 1024.0) } ?: ""
                                "Audio ${a.qualityLabel} · ${getAudioFamily(a)}$sizeStr"
                            }
                            else -> "Select a stream to continue"
                        }
                    }

                    Text(
                        text = summaryText,
                        style = MaterialTheme.typography.labelMedium.tabular(),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )

                    Spacer(Modifier.height(8.dp))

                    val isPlaylistSaveMode = !state.playlistSessionId.isNullOrBlank() && !state.playlistEntryId.isNullOrBlank()
                    val view = LocalView.current
                    GradientButton(
                        text = if (isPlaylistSaveMode) "Save" else stringResource(R.string.action_download),
                        icon = if (isPlaylistSaveMode) Icons.Rounded.Check else Icons.Rounded.Download,
                        enabled = state.selection.isValid,
                        onClick = {
                            if (isPlaylistSaveMode) {
                                val ps = app.playlistSessions[state.playlistSessionId]
                                val entryId = state.playlistEntryId
                                if (ps != null && entryId != null) {
                                    ps.perVideoOverrides[entryId] = state.selection
                                    ps.excludedEntryIds.remove(entryId)
                                }
                                runCatching {
                                    val flag = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.R) {
                                        HapticFeedbackConstants.CONFIRM
                                    } else {
                                        HapticFeedbackConstants.LONG_PRESS
                                    }
                                    view.performHapticFeedback(flag)
                                }
                                onBack?.invoke()
                            } else {
                                viewModel.buildDownloadItem()?.let(startDownload)
                            }
                        },
                    )
                }
            }
        }
    }
}

private fun androidx.compose.foundation.lazy.LazyListScope.fetchBlocksItems(
    result: FetchResult,
    state: FetchResultsUiState,
    mixExpanded: Boolean,
    onToggleMix: () -> Unit,
    videoExpanded: Boolean,
    onToggleVideo: () -> Unit,
    audioExpanded: Boolean,
    onToggleAudio: () -> Unit,
    subsExpanded: Boolean,
    onToggleSubs: () -> Unit,
    isMixSelected: Boolean,
    isSeparateSelected: Boolean,
    mixNote: String?,
    vidNote: String?,
    audNote: String?,
    videoFilters: List<String>,
    selectedVideoFilter: String,
    onSelectVideoFilter: (String) -> Unit,
    filteredVideoStreams: List<StreamFormat>,
    audioFilters: List<String>,
    selectedAudioFilter: String,
    onSelectAudioFilter: (String) -> Unit,
    filteredAudioStreams: List<StreamFormat>,
    settings: AppSettings,
    viewModel: FetchResultsViewModel,
) {
    // (a) Mix (Audio + Video)
    item {
        CollapsibleCard(
            title = "Mix (Audio + Video)",
            icon = Icons.Rounded.Layers,
            count = result.mixStreams.size,
            isExpanded = mixExpanded,
            onToggle = onToggleMix,
            isDimmed = isSeparateSelected,
            dimmedHint = if (isSeparateSelected) "Separate streams selected — choosing Mix replaces them." else null,
            selectedNote = if (!mixExpanded) mixNote else null,
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                result.mixStreams.forEach { stream ->
                    val isSelected = state.selection.mix?.id == stream.id
                    val isTop = stream == result.mixStreams.firstOrNull()
                    StreamSelectionRow(
                        stream = stream,
                        isSelected = isSelected,
                        isBest = isTop,
                        isAutoMerged = stream.isSynthesized,
                        useCheckbox = false,
                        onClick = { viewModel.onSelectMix(stream) },
                    )
                }
                if (result.mixStreams.isEmpty()) {
                    Text(
                        text = stringResource(R.string.video_only_no_audio),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(8.dp),
                    )
                }
            }
        }
    }

    // (b) Video
    item {
        CollapsibleCard(
            title = "Video",
            icon = Icons.Rounded.Movie,
            count = result.videoOnlyStreams.size,
            isExpanded = videoExpanded,
            onToggle = onToggleVideo,
            isDimmed = isMixSelected,
            dimmedHint = if (isMixSelected) "Mixed stream selected — choosing here replaces it." else null,
            selectedNote = if (!videoExpanded) vidNote else null,
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (videoFilters.size > 2) {
                    LazyRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(bottom = 4.dp),
                    ) {
                        items(videoFilters) { filter ->
                            val count = if (filter == "ALL") result.videoOnlyStreams.size
                            else result.videoOnlyStreams.count { getVideoFamily(it) == filter }
                            FilterPill(
                                label = filter,
                                count = count,
                                isSelected = filter == selectedVideoFilter,
                                onClick = { onSelectVideoFilter(filter) },
                            )
                        }
                    }
                }

                filteredVideoStreams.forEach { stream ->
                    val isSelected = state.selection.video?.id == stream.id
                    val isTop = stream == filteredVideoStreams.firstOrNull()
                    StreamSelectionRow(
                        stream = stream,
                        isSelected = isSelected,
                        isBest = isTop,
                        isAutoMerged = false,
                        useCheckbox = false,
                        onClick = { viewModel.onSelectVideo(if (isSelected) null else stream) },
                    )
                }
            }
        }
    }

    // (c) Audio
    item {
        CollapsibleCard(
            title = "Audio",
            icon = Icons.Rounded.MusicNote,
            count = result.audioOnlyStreams.size,
            isExpanded = audioExpanded,
            onToggle = onToggleAudio,
            isDimmed = isMixSelected,
            dimmedHint = if (isMixSelected) "Mixed stream selected — choosing here replaces it." else null,
            selectedNote = if (!audioExpanded) audNote else null,
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (audioFilters.size > 2) {
                    LazyRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(bottom = 4.dp),
                    ) {
                        items(audioFilters) { filter ->
                            val count = if (filter == "ALL") result.audioOnlyStreams.size
                            else result.audioOnlyStreams.count { getAudioFamily(it) == filter }
                            FilterPill(
                                label = filter,
                                count = count,
                                isSelected = filter == selectedAudioFilter,
                                onClick = { onSelectAudioFilter(filter) },
                            )
                        }
                    }
                }

                filteredAudioStreams.forEach { stream ->
                    val isSelected = state.selection.audio.any { it.id == stream.id }
                    val isTop = stream == filteredAudioStreams.firstOrNull()
                    StreamSelectionRow(
                        stream = stream,
                        isSelected = isSelected,
                        isBest = isTop,
                        isAutoMerged = false,
                        useCheckbox = state.multiAudioEnabled,
                        onClick = { viewModel.onToggleAudio(stream) },
                    )
                }

                val activeAudioFam = state.selection.audio.firstOrNull()?.let { getAudioFamily(it) } ?: "original format"
                val audioFooter = when {
                    state.selection.audio.size > 1 ->
                        "Multiple audio tracks (${state.selection.audio.size}) selected — saved as MKV."
                    state.multiAudioEnabled ->
                        "Multiple audio enabled — select 2+ tracks to save as MKV."
                    else ->
                        "Saved as $activeAudioFam — original quality, no conversion."
                }
                Text(
                    text = audioFooter,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(start = 4.dp, top = 4.dp),
                )
            }
        }
    }

    // (d) Subtitles
    if (result.subtitles.isNotEmpty()) {
        item {
            CollapsibleCard(
                title = "Subtitles",
                icon = Icons.Rounded.Subtitles,
                count = result.subtitles.size,
                isExpanded = subsExpanded,
                onToggle = onToggleSubs,
                selectedNote = if (!subsExpanded && state.selection.subtitles.isNotEmpty()) {
                    "${state.selection.subtitles.size} selected"
                } else null,
            ) {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    result.subtitles.forEach { track ->
                        val isChecked = state.selection.subtitles.contains(track)
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(12.dp))
                                .clickable { viewModel.onToggleSubtitle(track) }
                                .padding(horizontal = 8.dp, vertical = 6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Checkbox(
                                checked = isChecked,
                                onCheckedChange = { viewModel.onToggleSubtitle(track) },
                                colors = CheckboxDefaults.colors(checkedColor = MaterialTheme.colorScheme.primary),
                            )
                            Spacer(Modifier.width(8.dp))
                            Text(
                                text = track.languageLabel,
                                style = MaterialTheme.typography.bodyLarge,
                                color = MaterialTheme.colorScheme.onSurface,
                                modifier = Modifier.weight(1f, fill = false),
                            )
                            if (track.isAutoGenerated) {
                                Spacer(Modifier.width(8.dp))
                                PillChip(text = "Auto-generated")
                            }
                        }
                    }
                }
            }
        }
    }

    // (e) & (f) Include Chapters & Thumbnail
    item {
        Surface(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(20.dp),
            color = MaterialTheme.colorScheme.surface,
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
        ) {
            Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(12.dp))
                        .clickable { viewModel.onToggleChapters(!state.selection.includeChapters) }
                        .padding(horizontal = 8.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Checkbox(
                        checked = state.selection.includeChapters,
                        onCheckedChange = viewModel::onToggleChapters,
                        colors = CheckboxDefaults.colors(checkedColor = MaterialTheme.colorScheme.primary),
                    )
                    Spacer(Modifier.width(8.dp))
                    Text(
                        text = "Include Chapters",
                        style = MaterialTheme.typography.bodyLarge.copy(fontWeight = FontWeight.Medium),
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                }

                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(12.dp))
                        .clickable { viewModel.onToggleThumbnail(!state.selection.includeThumbnail) }
                        .padding(horizontal = 8.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Checkbox(
                        checked = state.selection.includeThumbnail,
                        onCheckedChange = viewModel::onToggleThumbnail,
                        colors = CheckboxDefaults.colors(checkedColor = MaterialTheme.colorScheme.primary),
                    )
                    Spacer(Modifier.width(8.dp))
                    Text(
                        text = "Include Thumbnail",
                        style = MaterialTheme.typography.bodyLarge.copy(fontWeight = FontWeight.Medium),
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                }
            }
        }
    }

    // (g) SponsorBlock (YouTube only — per-download single choice)
    if (DownloadRouter.isYouTubeVideoUrl(result.sourceUrl)) {
        item {
            YouTubeSponsorBlockCard(
                selectedChoice = state.selection.sponsorBlockChoice,
                settings = settings,
                onSelectChoice = viewModel::onSelectSponsorBlockChoice,
            )
        }
    }
}

@Composable
private fun YouTubeSponsorBlockCard(
    selectedChoice: SponsorBlockFetchChoice,
    settings: AppSettings,
    onSelectChoice: (SponsorBlockFetchChoice) -> Unit,
) {
    val chips = LocalChipPalette.current
    val activePillText = when (selectedChoice) {
        SponsorBlockFetchChoice.AS_PER_SETTING ->
            if (settings.sponsorBlockEnabled) "Preset: ${settings.sponsorBlockMode.settingsSummary}" else "Off"
        else -> selectedChoice.displayLabel
    }
    val activeSelectedByEffective =
        selectedChoice != SponsorBlockFetchChoice.AS_PER_SETTING || settings.sponsorBlockEnabled

    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(20.dp),
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 14.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(
                    imageVector = Icons.Rounded.ContentCut,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(20.dp),
                )
                Spacer(Modifier.width(10.dp))
                Text(
                    text = "SponsorBlock",
                    style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold),
                    color = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.weight(1f),
                )
                PillChip(
                    text = activePillText,
                    backgroundColor = if (activeSelectedByEffective) chips.primaryFill else chips.neutralFill,
                    contentColor = if (activeSelectedByEffective) chips.primaryText else chips.neutralText,
                )
            }
            Spacer(Modifier.height(4.dp))
            SponsorBlockFetchChoice.entries.forEach { choice ->
                val isSelected = selectedChoice == choice
                val label = when (choice) {
                    SponsorBlockFetchChoice.AS_PER_SETTING -> "As per setting (preset)"
                    else -> choice.displayLabel
                }
                val subtitle = when (choice) {
                    SponsorBlockFetchChoice.AS_PER_SETTING ->
                        if (settings.sponsorBlockEnabled) {
                            "Use Settings preset: ${settings.sponsorBlockMode.settingsSummary}"
                        } else {
                            "Currently Off in Settings"
                        }
                    SponsorBlockFetchChoice.ALL -> "Remove all SponsorBlock categories (sponsors, intros, fillers)"
                    SponsorBlockFetchChoice.SPONSOR_ONLY -> "Remove paid sponsor segments only"
                    SponsorBlockFetchChoice.RECOMMENDED -> "Remove sponsors, self-promo, interaction & non-music"
                }
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(12.dp))
                        .clickable { onSelectChoice(choice) }
                        .padding(horizontal = 4.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    RadioButton(
                        selected = isSelected,
                        onClick = { onSelectChoice(choice) },
                        colors = RadioButtonDefaults.colors(selectedColor = MaterialTheme.colorScheme.primary),
                    )
                    Spacer(Modifier.width(6.dp))
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = label,
                            style = MaterialTheme.typography.bodyMedium.copy(
                                fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Medium,
                            ),
                            color = MaterialTheme.colorScheme.onSurface,
                        )
                        Text(
                            text = subtitle,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun PlaylistFallbackBanner(notice: String?) {
    if (notice.isNullOrBlank()) return
    val isDark = com.videodownloader.app.ui.theme.LocalIsDarkTheme.current
    val fill = if (isDark) Color(0xFF13264A) else Color(0xFFEAF2FF)
    val border = if (isDark) Color(0xFF60A5FA) else Color(0xFF3B82F6)
    val textColor = if (isDark) Color(0xFF93C5FD) else Color(0xFF1D4ED8)
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(16.dp),
        color = fill,
        border = BorderStroke(1.dp, border),
    ) {
        Text(
            text = notice,
            style = MaterialTheme.typography.bodyMedium,
            color = textColor,
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp),
        )
    }
}

@Composable
private fun PreviewHeaderCard(
    result: FetchResult,
    sourceLabel: String,
    isLandscape: Boolean,
    playlistVideoIndex: Int = 0,
    playlistTotalCount: Int = 0,
) {
    val chips = LocalChipPalette.current
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(20.dp),
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
    ) {
        if (isLandscape) {
            Column(modifier = Modifier.padding(12.dp)) {
                PreviewThumbnailBox(
                    result = result,
                    modifier = Modifier
                        .fillMaxWidth()
                        .aspectRatio(16f / 9f)
                )
                Spacer(Modifier.height(12.dp))
                Text(
                    text = result.pageTitle ?: result.sourceUrl,
                    style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                Spacer(Modifier.height(6.dp))
                if (playlistVideoIndex > 0 && playlistTotalCount > 0) {
                    Text(
                        text = "Video $playlistVideoIndex of $playlistTotalCount",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                } else {
                    PillChip(
                        text = sourceLabel,
                        backgroundColor = chips.neutralFill,
                        contentColor = chips.neutralText,
                    )
                }
            }
        } else {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                PreviewThumbnailBox(
                    result = result,
                    modifier = Modifier.size(width = 112.dp, height = 63.dp)
                )

                Spacer(Modifier.width(12.dp))

                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = result.pageTitle ?: result.sourceUrl,
                        style = MaterialTheme.typography.bodyLarge.copy(fontWeight = FontWeight.SemiBold),
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Spacer(Modifier.height(6.dp))
                    if (playlistVideoIndex > 0 && playlistTotalCount > 0) {
                        Text(
                            text = "Video $playlistVideoIndex of $playlistTotalCount",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    } else {
                        PillChip(
                            text = sourceLabel,
                            backgroundColor = chips.neutralFill,
                            contentColor = chips.neutralText,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun PreviewThumbnailBox(result: FetchResult, modifier: Modifier) {
    Box(
        modifier = modifier
            .clip(RoundedCornerShape(14.dp))
            .background(ThumbnailGradient),
        contentAlignment = Alignment.Center,
    ) {
        if (!result.thumbnailUrl.isNullOrEmpty()) {
            AsyncImage(
                model = result.thumbnailUrl,
                contentDescription = null,
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize(),
            )
        }
        Box(
            modifier = Modifier
                .size(28.dp)
                .clip(CircleShape)
                .background(Color.White.copy(alpha = 0.85f)),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                imageVector = Icons.Rounded.PlayArrow,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary,
                modifier = Modifier.size(16.dp),
            )
        }
        result.durationMs?.takeIf { it > 0 }?.let { ms ->
            val totalSec = ms / 1000
            val min = totalSec / 60
            val sec = totalSec % 60
            Box(
                modifier = Modifier
                    .align(Alignment.BottomEnd)
                    .padding(4.dp)
                    .clip(RoundedCornerShape(6.dp))
                    .background(Color.Black.copy(alpha = 0.72f))
                    .padding(horizontal = 5.dp, vertical = 1.dp)
            ) {
                Text(
                    text = String.format(java.util.Locale.US, "%d:%02d", min, sec),
                    color = Color.White,
                    style = MaterialTheme.typography.labelSmall.tabular(),
                )
            }
        }
    }
}

@Composable
private fun CollapsibleCard(
    title: String,
    icon: ImageVector,
    count: Int,
    isExpanded: Boolean,
    onToggle: () -> Unit,
    modifier: Modifier = Modifier,
    isDimmed: Boolean = false,
    dimmedHint: String? = null,
    selectedNote: String? = null,
    content: @Composable () -> Unit,
) {
    val rotation by animateFloatAsState(targetValue = if (isExpanded) 180f else 0f, label = "card_chevron")

    Surface(
        modifier = modifier
            .fillMaxWidth()
            .then(if (isDimmed) Modifier.alpha(0.45f) else Modifier),
        shape = RoundedCornerShape(20.dp),
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
    ) {
        Column(modifier = Modifier.padding(12.dp)) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .defaultMinSize(minHeight = 48.dp)
                    .clickable(onClick = onToggle)
                    .padding(vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Box(
                    modifier = Modifier
                        .size(36.dp)
                        .clip(CircleShape)
                        .background(MaterialTheme.colorScheme.primaryContainer),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = icon,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(20.dp),
                    )
                }

                Spacer(Modifier.width(10.dp))

                Text(
                    text = title,
                    style = MaterialTheme.typography.titleMedium.copy(fontSize = 16.sp, fontWeight = FontWeight.SemiBold),
                    color = MaterialTheme.colorScheme.onSurface,
                )

                Spacer(Modifier.width(8.dp))

                PillChip(
                    text = count.toString(),
                    backgroundColor = MaterialTheme.colorScheme.surfaceVariant,
                    contentColor = MaterialTheme.colorScheme.onSurfaceVariant,
                )

                Spacer(Modifier.weight(1f))

                if (!selectedNote.isNullOrEmpty()) {
                    Text(
                        text = selectedNote,
                        style = MaterialTheme.typography.labelMedium.tabular(),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Spacer(Modifier.width(6.dp))
                }

                Icon(
                    imageVector = Icons.Rounded.ExpandMore,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier
                        .size(22.dp)
                        .rotate(rotation),
                )
            }

            if (isDimmed && dimmedHint != null) {
                Text(
                    text = dimmedHint,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.padding(start = 46.dp, top = 2.dp, bottom = 4.dp),
                )
            }

            AnimatedVisibility(visible = isExpanded) {
                Column(modifier = Modifier.padding(top = 8.dp)) {
                    content()
                }
            }
        }
    }
}

@Composable
private fun StreamSelectionRow(
    stream: StreamFormat,
    isSelected: Boolean,
    isBest: Boolean,
    isAutoMerged: Boolean,
    useCheckbox: Boolean,
    onClick: () -> Unit,
) {
    val view = LocalView.current
    val chips = LocalChipPalette.current
    val sizeLabel = stream.estimatedSizeBytes?.let { bytes ->
        if (bytes >= 1024L * 1024L * 1024L) "~%.1f GB".format(bytes / 1024.0 / 1024.0 / 1024.0)
        else "~%.1f MB".format(bytes / 1024.0 / 1024.0)
    } ?: ""

    val cleanQualityLabel = remember(stream.qualityLabel) {
        stream.qualityLabel.replace(Regex("""(?i)\s*\(auto-merged\)"""), "").trim()
    }
    val codecInfo = if (stream.codec.isNotBlank()) "${stream.container.uppercase()} · ${stream.codec}" else stream.container.uppercase()
    val a11y = "$cleanQualityLabel, $codecInfo, $sizeLabel" + if (isSelected) ", selected" else ""

    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .defaultMinSize(minHeight = 64.dp)
            .clip(RoundedCornerShape(16.dp))
            .semantics(mergeDescendants = true) { contentDescription = a11y }
            .clickable {
                view.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                onClick()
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
                .padding(horizontal = 12.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (useCheckbox) {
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
            }

            Spacer(Modifier.width(12.dp))

            Column(modifier = Modifier.weight(1f)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        text = cleanQualityLabel,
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
                    stream.languageLabel?.takeIf { it.isNotBlank() }?.let { lang ->
                        Spacer(Modifier.width(6.dp))
                        PillChip(text = lang)
                    }
                }
                Spacer(Modifier.height(2.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        text = codecInfo,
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

            if (sizeLabel.isNotEmpty()) {
                Text(
                    text = sizeLabel,
                    style = MaterialTheme.typography.labelLarge.tabular().copy(fontWeight = FontWeight.SemiBold),
                    color = MaterialTheme.colorScheme.onSurface,
                )
            }
        }
    }
}

@Composable
private fun FilterPill(
    label: String,
    count: Int,
    isSelected: Boolean,
    onClick: () -> Unit,
) {
    Surface(
        modifier = Modifier
            .height(36.dp)
            .clip(RoundedCornerShape(18.dp))
            .clickable(onClick = onClick),
        shape = RoundedCornerShape(18.dp),
        color = if (isSelected) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surface,
        border = BorderStroke(
            1.5.dp,
            if (isSelected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outline
        ),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 14.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Text(
                text = label,
                style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold),
                color = if (isSelected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface,
            )
            Surface(
                shape = RoundedCornerShape(9.dp),
                color = if (isSelected) MaterialTheme.colorScheme.surface else MaterialTheme.colorScheme.surfaceVariant,
                modifier = Modifier.height(18.dp)
            ) {
                Box(
                    modifier = Modifier.padding(horizontal = 6.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = count.toString(),
                        style = MaterialTheme.typography.labelSmall.tabular().copy(fontSize = 10.sp, fontWeight = FontWeight.Bold),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
    }
}

private fun resolveSourceBadge(url: String): String {
    val host = runCatching { Uri.parse(url).host?.lowercase() }.getOrNull().orEmpty()
    return when {
        host.contains("youtube.com") || host.contains("youtu.be") -> "YouTube"
        host.contains("instagram.com") -> "Instagram"
        host.contains("tiktok.com") -> "TikTok"
        host.contains("twitter.com") || host == "x.com" || host.endsWith(".x.com") -> "X"
        host.contains("reddit.com") -> "Reddit"
        host.contains("vimeo.com") -> "Vimeo"
        host.contains("soundcloud.com") -> "SoundCloud"
        host.isNotBlank() -> host.removePrefix("www.")
        else -> "Web"
    }
}

private fun getVideoFamily(stream: StreamFormat): String {
    val c = stream.codec.lowercase()
    return when {
        c.contains("av01") || c.contains("av1") -> "AV01"
        c.contains("vp9") || c.contains("vp09") -> "VP9"
        c.contains("avc") || c.contains("h264") || c.contains("h.264") -> "AVC"
        else -> stream.container.uppercase()
    }
}

private fun getAudioFamily(stream: StreamFormat): String {
    val c = stream.codec.lowercase()
    val cont = stream.container.lowercase()
    return when {
        c.contains("opus") || cont.contains("opus") || cont.contains("webm") -> "OPUS"
        c.contains("mp4a") || c.contains("aac") || cont.contains("m4a") -> "M4A"
        cont.contains("mp3") -> "MP3"
        else -> stream.container.uppercase()
    }
}
