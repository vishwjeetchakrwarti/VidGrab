package com.videodownloader.app.ui.playlist

import android.content.Intent
import android.view.HapticFeedbackConstants
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.PlaylistPlay
import androidx.compose.material.icons.rounded.Checklist
import androidx.compose.material.icons.rounded.ChevronRight
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import coil.compose.AsyncImage
import com.videodownloader.app.VideoDownloaderApp
import com.videodownloader.app.data.engine.PlaylistCheckResult
import com.videodownloader.app.data.engine.PlaylistEngine
import com.videodownloader.app.data.engine.PlaylistSessionState
import com.videodownloader.app.data.engine.RouteResult
import com.videodownloader.app.data.model.PlaylistQualityChoice
import com.videodownloader.app.data.model.PlaylistQualityKind
import com.videodownloader.app.data.model.PlaylistVideoState
import com.videodownloader.app.service.DownloadForegroundService
import com.videodownloader.app.ui.components.GradientButton
import com.videodownloader.app.ui.components.PillChip
import com.videodownloader.app.ui.components.rememberBatchDownloadStarter
import com.videodownloader.app.ui.theme.LocalActionGradient
import com.videodownloader.app.ui.theme.LocalChipPalette
import com.videodownloader.app.ui.theme.LocalIsDarkTheme
import com.videodownloader.app.ui.theme.ThumbnailGradient
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

@Composable
fun PlaylistFetchResultsScreen(
    sessionId: String,
    onOpenVideoWise: () -> Unit,
    onDownloadQueued: (queuedCount: Int) -> Unit,
    onBack: () -> Unit,
    snackbarHostState: SnackbarHostState = remember { SnackbarHostState() },
) {
    val context = LocalContext.current
    val app = context.applicationContext as VideoDownloaderApp
    val session = app.playlistSessions[sessionId]
    val view = LocalView.current
    val scope = rememberCoroutineScope()
    val chips = LocalChipPalette.current
    val isDark = LocalIsDarkTheme.current
    val startBatchDownload = rememberBatchDownloadStarter(
        snackbarHostState = snackbarHostState,
        onEnqueued = { enqueued -> onDownloadQueued(enqueued.size) },
    )

    if (session == null) {
        PlaylistMissingState(onBack = onBack)
        return
    }

    var info by remember(sessionId) { mutableStateOf(session.info) }
    var isResolving by remember(sessionId) {
        mutableStateOf(session.isResolvingPlaylist && session.info.entries.isEmpty())
    }
    var resolveError by remember(sessionId) { mutableStateOf(session.checkError) }
    var isAnalyzing by remember(sessionId) { mutableStateOf(session.isAnalyzing) }
    var analyzedDone by remember(sessionId) { mutableIntStateOf(session.analyzedDone) }
    var currentEpisodeTitle by remember(sessionId) { mutableStateOf(session.currentAnalyzingTitle) }
    var retryTick by remember(sessionId) { mutableIntStateOf(0) }
    var revisionTick by remember(sessionId) { mutableIntStateOf(0) }
    var isVideoTab by rememberSaveable(sessionId) {
        mutableStateOf(session.selectedCommonQuality?.kind != PlaylistQualityKind.AUDIO)
    }
    var selectedChoice by remember(sessionId) { mutableStateOf(session.selectedCommonQuality) }
    var analysisJob by remember { mutableStateOf<Job?>(null) }

    var commonQualities by remember(sessionId) {
        mutableStateOf(PlaylistEngine.computePlaylistQualities(session.analyses.values.toList()))
    }

    // Refresh selection & fallback summary whenever returning from Choose Video
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner, sessionId) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                selectedChoice = session.selectedCommonQuality
                revisionTick++
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    fun pickDefaultChoice(qualities: com.videodownloader.app.data.engine.PlaylistCommonQualities) {
        val current = selectedChoice ?: session.selectedCommonQuality
        if (current != null) {
            selectedChoice = current
            session.selectedCommonQuality = current
            isVideoTab = current.kind != PlaylistQualityKind.AUDIO
            return
        }
        val preferredVideo = qualities.videoQualities.firstOrNull { it.heightPx == 1080 }
            ?: qualities.videoQualities.firstOrNull()
        val chosen = preferredVideo ?: qualities.audioQualities.firstOrNull()
        selectedChoice = chosen
        session.selectedCommonQuality = chosen
        isVideoTab = chosen?.kind != PlaylistQualityKind.AUDIO
    }

    // Immediately resolve playlist URL (if pending) and start analyzing all videos in parallel
    LaunchedEffect(sessionId, retryTick) {
        if (session.info.entries.isEmpty() && !session.pendingUrl.isNullOrBlank()) {
            isResolving = true
            resolveError = null
            session.isResolvingPlaylist = true
            session.checkError = null

            when (val res = app.playlistEngine.checkPlaylist(session.pendingUrl!!, session.headers)) {
                is PlaylistCheckResult.Ready -> {
                    session.setInfoAndPopulate(res.info)
                    info = res.info
                    isResolving = false
                }
                is PlaylistCheckResult.EmptyPlaylist -> {
                    val err = RouteResult.EmptyFormatList
                    resolveError = err
                    session.checkError = err
                    session.isResolvingPlaylist = false
                    isResolving = false
                    return@LaunchedEffect
                }
                is PlaylistCheckResult.AllUnavailable -> {
                    val err = RouteResult.PermanentError("All videos in this playlist are unavailable.")
                    resolveError = err
                    session.checkError = err
                    session.isResolvingPlaylist = false
                    isResolving = false
                    return@LaunchedEffect
                }
                is PlaylistCheckResult.Failure -> {
                    resolveError = res.routeError
                    session.checkError = res.routeError
                    session.isResolvingPlaylist = false
                    isResolving = false
                    return@LaunchedEffect
                }
            }
        }

        if (session.info.entries.isNotEmpty() && !session.analysisCompleted && analysisJob?.isActive != true) {
            isAnalyzing = true
            session.isAnalyzing = true
            analyzedDone = session.analyses.values.count { it.state != PlaylistVideoState.PENDING }
            session.analyzedDone = analyzedDone
            val job = scope.launch {
                try {
                    app.playlistEngine.analyzePlaylist(session) { done, _, currentTitle ->
                        analyzedDone = done
                        session.analyzedDone = done
                        if (!currentTitle.isNullOrBlank()) {
                            currentEpisodeTitle = currentTitle
                            session.currentAnalyzingTitle = currentTitle
                        }
                        if (done % 2 == 0 || done >= session.info.entries.size) {
                            commonQualities = PlaylistEngine.computePlaylistQualities(session.analyses.values.toList())
                        }
                    }
                    session.analysisCompleted = true
                } finally {
                    session.isAnalyzing = false
                    isAnalyzing = false
                    val computed = PlaylistEngine.computePlaylistQualities(session.analyses.values.toList())
                    commonQualities = computed
                    pickDefaultChoice(computed)
                    revisionTick++
                }
            }
            analysisJob = job
        } else if (session.analysisCompleted) {
            val computed = PlaylistEngine.computePlaylistQualities(session.analyses.values.toList())
            commonQualities = computed
            pickDefaultChoice(computed)
            isAnalyzing = false
        }
    }

    val totalCount = info.entries.size
    val activeQualities = if (isVideoTab) commonQualities.videoQualities else commonQualities.audioQualities
    val summary = remember(sessionId, revisionTick, selectedChoice, commonQualities, isAnalyzing, totalCount) {
        PlaylistQueueHelper.evaluatePlaylistSummary(session, selectedChoice)
    }

    val showStickyBottom = !isResolving && !isAnalyzing && resolveError == null && totalCount > 0

    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
    ) { innerPadding ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding),
        ) {
            Column(modifier = Modifier.fillMaxSize()) {
                // Top bar matching mockup ("<- Playlist Fetch Results")
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Surface(
                        onClick = {
                            analysisJob?.cancel()
                            onBack()
                        },
                        modifier = Modifier.size(40.dp),
                        shape = CircleShape,
                        color = MaterialTheme.colorScheme.surface,
                        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
                    ) {
                        Box(contentAlignment = Alignment.Center) {
                            Icon(
                                imageVector = Icons.AutoMirrored.Rounded.ArrowBack,
                                contentDescription = "Back",
                                tint = MaterialTheme.colorScheme.onSurface,
                                modifier = Modifier.size(20.dp),
                            )
                        }
                    }
                    Spacer(Modifier.width(12.dp))
                    Text(
                        text = "Playlist Fetch Results",
                        style = MaterialTheme.typography.titleLarge.copy(fontWeight = FontWeight.Bold),
                        color = MaterialTheme.colorScheme.onBackground,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }

                LazyColumn(
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(
                        start = 16.dp,
                        end = 16.dp,
                        top = 4.dp,
                        bottom = if (showStickyBottom) 148.dp else 28.dp,
                    ),
                    verticalArrangement = Arrangement.spacedBy(14.dp),
                ) {
                    // 1. Playlist Header Card
                    item {
                        Surface(
                            modifier = Modifier.fillMaxWidth(),
                            shape = RoundedCornerShape(20.dp),
                            color = MaterialTheme.colorScheme.surface,
                            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
                        ) {
                            Column(modifier = Modifier.padding(14.dp)) {
                                Box(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .aspectRatio(16f / 9f)
                                        .clip(RoundedCornerShape(14.dp))
                                        .background(ThumbnailGradient),
                                ) {
                                    val thumb = info.firstThumbnailUrl
                                    if (!thumb.isNullOrBlank()) {
                                        AsyncImage(
                                            model = thumb,
                                            contentDescription = null,
                                            contentScale = ContentScale.Crop,
                                            modifier = Modifier.fillMaxSize(),
                                        )
                                    }
                                    Box(
                                        modifier = Modifier
                                            .align(Alignment.BottomEnd)
                                            .padding(10.dp)
                                            .size(34.dp)
                                            .clip(CircleShape)
                                            .background(Color.White.copy(alpha = 0.92f)),
                                        contentAlignment = Alignment.Center,
                                    ) {
                                        Icon(
                                            imageVector = Icons.AutoMirrored.Rounded.PlaylistPlay,
                                            contentDescription = null,
                                            tint = MaterialTheme.colorScheme.primary,
                                            modifier = Modifier.size(20.dp),
                                        )
                                    }
                                }

                                Spacer(Modifier.height(12.dp))

                                Text(
                                    text = info.title,
                                    style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold),
                                    color = MaterialTheme.colorScheme.onSurface,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis,
                                )

                                Spacer(Modifier.height(8.dp))

                                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    PillChip(
                                        text = info.sourceLabel,
                                        backgroundColor = chips.neutralFill,
                                        contentColor = chips.neutralText,
                                    )
                                    val countText = when {
                                        isResolving -> "Loading..."
                                        totalCount == 1 -> "1 video"
                                        else -> "$totalCount videos"
                                    }
                                    PillChip(
                                        text = countText,
                                        backgroundColor = chips.neutralFill,
                                        contentColor = chips.neutralText,
                                    )
                                }
                            }
                        }
                    }

                    // 2. Error card OR Analyzing card OR Fetch Results + Choose Video cards
                    if (resolveError != null) {
                        item {
                            PlaylistResolveErrorCard(
                                error = resolveError!!,
                                onRetry = {
                                    session.isResolvingPlaylist = true
                                    session.checkError = null
                                    resolveError = null
                                    retryTick++
                                },
                                onBack = onBack,
                            )
                        }
                    } else if (isResolving || isAnalyzing) {
                        item {
                            AnalyzingProgressCard(
                                isResolving = isResolving,
                                done = analyzedDone,
                                total = totalCount,
                                currentEpisodeTitle = currentEpisodeTitle,
                                onCancel = {
                                    if (isResolving) {
                                        onBack()
                                    } else {
                                        analysisJob?.cancel()
                                        session.isAnalyzing = false
                                        session.analysisCompleted = true
                                        isAnalyzing = false
                                        val computed = PlaylistEngine.computePlaylistQualities(session.analyses.values.toList())
                                        commonQualities = computed
                                        pickDefaultChoice(computed)
                                        revisionTick++
                                    }
                                },
                            )
                        }
                    } else {
                        // Fetch Results card ("2. After fetched.png")
                        item {
                            Surface(
                                modifier = Modifier.fillMaxWidth(),
                                shape = RoundedCornerShape(20.dp),
                                color = MaterialTheme.colorScheme.surface,
                                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
                            ) {
                                Column(modifier = Modifier.padding(16.dp)) {
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        horizontalArrangement = Arrangement.SpaceBetween,
                                        verticalAlignment = Alignment.CenterVertically,
                                    ) {
                                        Text(
                                            text = "Fetch Results",
                                            style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold),
                                            color = MaterialTheme.colorScheme.onSurface,
                                        )
                                        PillChip(
                                            text = "${activeQualities.size} ${if (activeQualities.size == 1) "quality" else "qualities"} found",
                                            backgroundColor = chips.neutralFill,
                                            contentColor = chips.neutralText,
                                        )
                                    }

                                    Spacer(Modifier.height(12.dp))

                                    // Video | Audio segmented pill toggle
                                    Surface(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .height(44.dp),
                                        shape = RoundedCornerShape(22.dp),
                                        color = MaterialTheme.colorScheme.surfaceVariant,
                                    ) {
                                        Row(
                                            modifier = Modifier
                                                .fillMaxSize()
                                                .padding(4.dp),
                                        ) {
                                            SegmentTab(
                                                label = "Video",
                                                selected = isVideoTab,
                                                modifier = Modifier.weight(1f),
                                                onClick = {
                                                    if (!isVideoTab) {
                                                        isVideoTab = true
                                                        val next = commonQualities.videoQualities.firstOrNull { it.heightPx == 1080 }
                                                            ?: commonQualities.videoQualities.firstOrNull()
                                                        if (next != null) {
                                                            selectedChoice = next
                                                            session.selectedCommonQuality = next
                                                        }
                                                    }
                                                },
                                            )
                                            SegmentTab(
                                                label = "Audio",
                                                selected = !isVideoTab,
                                                modifier = Modifier.weight(1f),
                                                onClick = {
                                                    if (isVideoTab) {
                                                        isVideoTab = false
                                                        val next = commonQualities.audioQualities.firstOrNull()
                                                        if (next != null) {
                                                            selectedChoice = next
                                                            session.selectedCommonQuality = next
                                                        }
                                                    }
                                                },
                                            )
                                        }
                                    }

                                    Spacer(Modifier.height(14.dp))

                                    if (activeQualities.isEmpty()) {
                                        Column(
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .padding(vertical = 12.dp),
                                            horizontalAlignment = Alignment.CenterHorizontally,
                                        ) {
                                            Text(
                                                text = if (isVideoTab) "No video qualities detected yet." else "No audio qualities detected yet.",
                                                style = MaterialTheme.typography.bodyMedium,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            )
                                            if (analyzedDone < totalCount) {
                                                Spacer(Modifier.height(8.dp))
                                                TextButton(
                                                    onClick = {
                                                        session.analysisCompleted = false
                                                        retryTick++
                                                    },
                                                ) {
                                                    Text("Resume analyzing remaining videos")
                                                }
                                            }
                                        }
                                    } else {
                                        // 3-column quality grid
                                        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                            activeQualities.chunked(3).forEach { rowChoices ->
                                                Row(
                                                    modifier = Modifier.fillMaxWidth(),
                                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                                ) {
                                                    rowChoices.forEach { choice ->
                                                        val isSelected = selectedChoice == choice
                                                        QualityGridCell(
                                                            choice = choice,
                                                            selected = isSelected,
                                                            modifier = Modifier.weight(1f),
                                                            onClick = {
                                                                selectedChoice = choice
                                                                session.selectedCommonQuality = choice
                                                                revisionTick++
                                                            },
                                                        )
                                                    }
                                                    repeat(3 - rowChoices.size) {
                                                        Spacer(Modifier.weight(1f))
                                                    }
                                                }
                                            }
                                        }

                                        val chosen = selectedChoice
                                        if (chosen != null && summary.fallbackCount > 0 && summary.selectedCount > 0) {
                                            Spacer(Modifier.height(12.dp))
                                            val fallbackBlue = if (isDark) Color(0xFF60A5FA) else Color(0xFF1D4ED8)
                                            val countWord = if (summary.fallbackCount == 1) "video doesn\u2019t" else "videos don\u2019t"
                                            val verbWord = if (summary.fallbackCount == 1) "It uses" else "They use"
                                            Text(
                                                text = "${summary.fallbackCount} of ${summary.selectedCount} $countWord have ${chosen.displayLabel}. $verbWord the next lower quality.",
                                                style = MaterialTheme.typography.bodySmall.copy(fontWeight = FontWeight.Medium),
                                                color = fallbackBlue,
                                            )
                                        }
                                    }
                                }
                            }
                        }

                        // Choose Video card directly below Fetch Results ("2. After fetched.png")
                        item {
                            Surface(
                                onClick = onOpenVideoWise,
                                modifier = Modifier.fillMaxWidth(),
                                shape = RoundedCornerShape(20.dp),
                                color = MaterialTheme.colorScheme.surface,
                                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
                            ) {
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(horizontal = 16.dp, vertical = 14.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Box(
                                        modifier = Modifier
                                            .size(40.dp)
                                            .clip(CircleShape)
                                            .background(MaterialTheme.colorScheme.primaryContainer),
                                        contentAlignment = Alignment.Center,
                                    ) {
                                        Icon(
                                            imageVector = Icons.Rounded.Checklist,
                                            contentDescription = null,
                                            tint = MaterialTheme.colorScheme.primary,
                                            modifier = Modifier.size(20.dp),
                                        )
                                    }

                                    Spacer(Modifier.width(12.dp))

                                    Column(modifier = Modifier.weight(1f)) {
                                        Text(
                                            text = "Choose Video",
                                            style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold),
                                            color = MaterialTheme.colorScheme.onSurface,
                                        )
                                        val subParts = buildList {
                                            add("${summary.selectedCount} of $totalCount selected")
                                            if (summary.fallbackCount > 0) add("${summary.fallbackCount} lower quality")
                                            if (summary.overrideCount > 0) add("${summary.overrideCount} custom")
                                        }
                                        Text(
                                            text = subParts.joinToString(" · "),
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                    }

                                    Icon(
                                        imageVector = Icons.Rounded.ChevronRight,
                                        contentDescription = null,
                                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                        modifier = Modifier.size(22.dp),
                                    )
                                }
                            }
                        }
                    }
                }
            }

            // Sticky bottom Download bar ("2. After fetched.png")
            if (showStickyBottom) {
                Surface(
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .fillMaxWidth()
                        .shadow(elevation = 12.dp),
                    color = MaterialTheme.colorScheme.surface.copy(alpha = 0.96f),
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp, vertical = 12.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
                        val chosen = selectedChoice
                        val summaryLine = when {
                            summary.selectedCount <= 0 -> "Select at least 1 video to continue"
                            chosen != null -> buildList {
                                add("${summary.selectedCount} ${if (summary.selectedCount == 1) "video" else "videos"}")
                                add(chosen.displayLabel)
                                if (summary.fallbackCount > 0) add("${summary.fallbackCount} lower quality")
                            }.joinToString(" · ")
                            else -> "${summary.selectedCount} videos selected"
                        }
                        Text(
                            text = summaryLine,
                            style = MaterialTheme.typography.bodySmall.copy(fontWeight = FontWeight.Medium),
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            textAlign = TextAlign.Center,
                        )
                        Spacer(Modifier.height(8.dp))
                        val canDownload = summary.selectedCount > 0 && (chosen != null || summary.overrideCount > 0)
                        GradientButton(
                            text = "Download",
                            icon = Icons.Rounded.Download,
                            height = 54.dp,
                            enabled = canDownload,
                            onClick = {
                                session.selectedCommonQuality = selectedChoice
                                val items = PlaylistQueueHelper.buildDownloadItemsFromPlan(session)
                                if (items.isEmpty()) {
                                    app.emitSnackbar("No downloadable videos selected")
                                } else {
                                    startBatchDownload(items)
                                }
                            },
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun AnalyzingProgressCard(
    isResolving: Boolean,
    done: Int,
    total: Int,
    currentEpisodeTitle: String?,
    onCancel: () -> Unit,
) {
    val gradient = LocalActionGradient.current
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(20.dp),
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
    ) {
        Column(modifier = Modifier.padding(16.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.Top,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    val heading = if (isResolving || total <= 0) {
                        "Analyzing playlist..."
                    } else {
                        "Analyzing ${done.coerceIn(1, total)} of $total videos..."
                    }
                    Text(
                        text = heading,
                        style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold),
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                    Spacer(Modifier.height(4.dp))
                    val subtitle = currentEpisodeTitle?.takeIf { it.isNotBlank() }
                        ?: "Qualities available in every video will be listed here."
                    Text(
                        text = subtitle,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }

                Spacer(Modifier.width(8.dp))

                TextButton(
                    onClick = onCancel,
                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                ) {
                    Text(
                        text = "Cancel",
                        style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.SemiBold),
                        color = MaterialTheme.colorScheme.primary,
                    )
                }
            }

            Spacer(Modifier.height(14.dp))

            if (isResolving || total <= 0) {
                LinearProgressIndicator(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(8.dp)
                        .clip(RoundedCornerShape(4.dp)),
                    color = MaterialTheme.colorScheme.primary,
                    trackColor = MaterialTheme.colorScheme.surfaceVariant,
                )
            } else {
                val fraction = (done.toFloat() / total.toFloat()).coerceIn(0.04f, 1f)
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(8.dp)
                        .clip(RoundedCornerShape(4.dp))
                        .background(MaterialTheme.colorScheme.surfaceVariant),
                ) {
                    Box(
                        modifier = Modifier
                            .fillMaxHeight()
                            .fillMaxWidth(fraction)
                            .clip(RoundedCornerShape(4.dp))
                            .background(gradient),
                    )
                }
            }
        }
    }
}

@Composable
private fun SegmentTab(
    label: String,
    selected: Boolean,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    Surface(
        onClick = onClick,
        modifier = modifier.fillMaxHeight(),
        shape = RoundedCornerShape(18.dp),
        color = if (selected) MaterialTheme.colorScheme.surface else Color.Transparent,
        shadowElevation = if (selected) 2.dp else 0.dp,
    ) {
        Box(contentAlignment = Alignment.Center) {
            Text(
                text = label,
                style = MaterialTheme.typography.labelLarge.copy(
                    fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
                ),
                color = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun QualityGridCell(
    choice: PlaylistQualityChoice,
    selected: Boolean,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    val bg = if (selected) {
        MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.65f)
    } else {
        MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.7f)
    }
    val border = if (selected) {
        BorderStroke(1.5.dp, MaterialTheme.colorScheme.primary)
    } else {
        BorderStroke(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.55f))
    }

    Surface(
        onClick = onClick,
        modifier = modifier.height(62.dp),
        shape = RoundedCornerShape(14.dp),
        color = bg,
        border = border,
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(horizontal = 6.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center,
        ) {
            Text(
                text = choice.displayLabel,
                style = MaterialTheme.typography.titleSmall.copy(
                    fontWeight = FontWeight.Bold,
                    fontSize = 15.sp,
                ),
                color = if (selected) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Spacer(Modifier.height(2.dp))
            Text(
                text = "${choice.availableCount} of ${choice.totalReadyCount}",
                style = MaterialTheme.typography.labelSmall,
                color = if (selected) MaterialTheme.colorScheme.onPrimaryContainer.copy(alpha = 0.85f) else MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
            )
        }
    }
}

@Composable
private fun PlaylistResolveErrorCard(
    error: RouteResult,
    onRetry: () -> Unit,
    onBack: () -> Unit,
) {
    val msg = when (error) {
        is RouteResult.NoInternet -> "No internet connection. Check your network and try again."
        is RouteResult.EmptyFormatList -> "This playlist has no downloadable videos."
        is RouteResult.ExpiredLink -> error.rawMessage.ifBlank { "Playlist link expired." }
        is RouteResult.PermanentError -> error.rawMessage.ifBlank { "Unable to load this playlist." }
        is RouteResult.ExtractorError -> error.rawMessage.ifBlank { "Couldn\u2019t read this playlist." }
        RouteResult.UnrecognizedLink -> "Couldn\u2019t recognize this playlist link."
        else -> "Failed to load playlist."
    }
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(20.dp),
        color = MaterialTheme.colorScheme.errorContainer,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.error.copy(alpha = 0.45f)),
    ) {
        Column(modifier = Modifier.padding(16.dp)) {
            Text(
                text = "Couldn\u2019t load playlist",
                style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold),
                color = MaterialTheme.colorScheme.onErrorContainer,
            )
            Spacer(Modifier.height(6.dp))
            Text(
                text = msg,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onErrorContainer,
            )
            Spacer(Modifier.height(14.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                OutlinedButton(
                    onClick = onBack,
                    modifier = Modifier.weight(1f),
                    shape = RoundedCornerShape(14.dp),
                ) {
                    Text("Back")
                }
                Button(
                    onClick = onRetry,
                    modifier = Modifier.weight(1f),
                    shape = RoundedCornerShape(14.dp),
                ) {
                    Icon(Icons.Rounded.Refresh, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(6.dp))
                    Text("Retry")
                }
            }
        }
    }
}

@Composable
private fun PlaylistMissingState(onBack: () -> Unit) {
    Box(
        modifier = Modifier
            .fillMaxSize()
            .padding(24.dp),
        contentAlignment = Alignment.Center,
    ) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Text(
                text = "Playlist session expired",
                style = MaterialTheme.typography.titleMedium,
            )
            Spacer(Modifier.height(12.dp))
            Button(onClick = onBack, shape = RoundedCornerShape(14.dp)) {
                Text("Go back")
            }
        }
    }
}
