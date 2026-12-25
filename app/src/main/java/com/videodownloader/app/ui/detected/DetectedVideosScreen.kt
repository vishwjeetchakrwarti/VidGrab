package com.videodownloader.app.ui.detected

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material.icons.outlined.Radar
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil.compose.AsyncImage
import com.videodownloader.app.data.browser.BrowserCookieHelper
import com.videodownloader.app.data.browser.CaptureKind
import com.videodownloader.app.data.browser.CapturedVideo
import com.videodownloader.app.data.browser.MediaDetector
import com.videodownloader.app.data.browser.ResolveState
import com.videodownloader.app.data.engine.RouteResult
import com.videodownloader.app.data.model.*
import com.videodownloader.app.ui.components.PillChip
import com.videodownloader.app.ui.components.rememberDownloadStarter
import com.videodownloader.app.ui.quickpopup.QuickDownloadSheet
import com.videodownloader.app.ui.quickpopup.QuickTab
import com.videodownloader.app.ui.quickpopup.SheetOrigin
import com.videodownloader.app.ui.theme.LocalActionGradient
import com.videodownloader.app.ui.theme.LocalChipPalette
import com.videodownloader.app.ui.theme.ThumbnailGradient
import com.videodownloader.app.util.currentApp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewmodel.compose.viewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import java.util.UUID
import kotlin.math.absoluteValue

data class DetectedQuickSheetState(
    val isOpen: Boolean = false,
    val selectedVideo: CapturedVideo? = null,
    val fetchResult: FetchResult? = null,
    val routeError: RouteResult? = null,
    val isLoading: Boolean = false,
    val retryStatus: Pair<Int, Int>? = null,
    val selectedTabName: String? = null,
    val selectedStreamId: String? = null,
)

class DetectedSheetViewModel : ViewModel() {
    private val _quickSheet = MutableStateFlow(DetectedQuickSheetState())
    val quickSheet: StateFlow<DetectedQuickSheetState> = _quickSheet.asStateFlow()

    fun openForEntry(entry: CapturedVideo, cachedResult: FetchResult?, headers: RequestHeaders, defaultTabName: String) {
        _quickSheet.value = DetectedQuickSheetState(
            isOpen = true,
            selectedVideo = entry,
            fetchResult = cachedResult?.copy(headers = headers),
            isLoading = cachedResult == null,
            selectedTabName = defaultTabName,
        )
    }

    fun setLoading(loading: Boolean) {
        _quickSheet.update { it.copy(isLoading = loading, routeError = null, retryStatus = null) }
    }

    fun setRetry(attempt: Int, max: Int) {
        _quickSheet.update { it.copy(retryStatus = attempt to max) }
    }

    fun setResult(result: FetchResult?, error: RouteResult?) {
        _quickSheet.update { it.copy(fetchResult = result, routeError = error, isLoading = false, retryStatus = null) }
    }

    fun setSelection(tabName: String? = null, streamId: String? = null) {
        _quickSheet.update {
            it.copy(
                selectedTabName = tabName ?: it.selectedTabName,
                selectedStreamId = streamId ?: it.selectedStreamId,
            )
        }
    }

    fun dismiss() {
        _quickSheet.update { it.copy(isOpen = false) }
    }
}

/**
 * §4.5 / Design §5 Detected screen:
 * Lists ONLY videos caught by the internal browser, grouped by site.
 * Tapping a card opens the Quick Download sheet over Detected.
 */
@Composable
fun DetectedVideosScreen(
    onOpenInBrowser: (String) -> Unit = {},
    onNavigateToFetchResults: (FetchHandoff) -> Unit = {},
    onNavigateToUpdates: () -> Unit = {},
    sheetViewModel: DetectedSheetViewModel = viewModel(),
) {
    val app = currentApp()
    val dao = app.capturedVideoDao
    val context = LocalContext.current
    val coroutineScope = rememberCoroutineScope()
    val snackbarHostState = remember { SnackbarHostState() }
    val listState = rememberLazyListState()
    val json = remember { Json { ignoreUnknownKeys = true } }

    val entries by dao.observeAll().collectAsState(initial = emptyList())
    val settings by app.settingsRepository.settingsFlow.collectAsState(initial = AppSettings())
    val quickSheet by sheetViewModel.quickSheet.collectAsState()

    LaunchedEffect(Unit) {
        dao.markAllSeen()
    }

    // Group by host (order preserved = most recently active site first, newest card first inside group)
    val groupedEntries = remember(entries) {
        entries.groupBy { it.host }
    }

    val startDownload = rememberDownloadStarter(
        snackbarHostState = snackbarHostState,
        onEnqueued = {
            coroutineScope.launch {
                snackbarHostState.showSnackbar("Added to downloads")
            }
        }
    )

    fun resolveEntry(
        entry: CapturedVideo,
        forceCookies: Boolean = false,
        forceDirect: Boolean = false,
        autoRetriedCookies: Boolean = false,
    ) {
        sheetViewModel.setLoading(true)
        coroutineScope.launch {
            val headers = MediaDetector.buildRouterHeaders(entry, forceBrowserCookies = forceCookies)
            when (val res = app.downloadRouter.fetch(
                url = entry.url,
                headers = headers,
                forceDirect = forceDirect,
                maxRetries = 2,
                multiAudioEnabled = settings.multiAudioTrackEnabled,
                sponsorBlockEnabled = settings.sponsorBlockEnabled,
                onRetry = { a, m -> sheetViewModel.setRetry(a, m) }
            )) {
                is RouteResult.Fetched -> {
                    val mergedHeaders = if (res.result.headers.hasAuthOrCookie() || !res.result.headers.userAgent.isNullOrBlank()) {
                        res.result.headers
                    } else {
                        headers
                    }
                    sheetViewModel.setResult(res.result.copy(headers = mergedHeaders), null)
                }
                is RouteResult.PermanentError -> {
                    if (res.isSignInOrAgeGate &&
                        !forceCookies &&
                        !autoRetriedCookies &&
                        BrowserCookieHelper.hasAuthCookiesForUrl(entry.url)
                    ) {
                        resolveEntry(
                            entry = entry,
                            forceCookies = true,
                            forceDirect = forceDirect,
                            autoRetriedCookies = true,
                        )
                    } else {
                        sheetViewModel.setResult(null, res)
                    }
                }
                else -> sheetViewModel.setResult(null, res)
            }
        }
    }

    fun openQuickSheet(entry: CapturedVideo) {
        val defaultTab = if (settings.lastQuickTab == "AUDIO") QuickTab.AUDIO.name else QuickTab.VIDEO.name
        val cached = if (entry.isStreamsFresh()) {
            runCatching { json.decodeFromString<FetchResult>(entry.streamsJson!!) }.getOrNull()
        } else null
        val headers = MediaDetector.buildRouterHeaders(entry)
        sheetViewModel.openForEntry(entry, cached, headers, defaultTab)
        if (cached == null) {
            resolveEntry(entry)
        }
    }

    Scaffold(
        contentWindowInsets = WindowInsets(0, 0, 0, 0),
        snackbarHost = {
            SnackbarHost(
                hostState = snackbarHostState,
                modifier = Modifier.padding(bottom = 84.dp)
            )
        }
    ) { padding ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .statusBarsPadding()
                .padding(padding)
                .background(MaterialTheme.colorScheme.background)
        ) {
            if (entries.isEmpty()) {
                EmptyDetectedState(
                    onOpenBrowser = { onOpenInBrowser("") }
                )
            } else {
                LazyColumn(
                    state = listState,
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 16.dp, bottom = 104.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    item {
                        Column {
                            Text(
                                text = "Detected",
                                style = MaterialTheme.typography.titleLarge,
                                fontWeight = FontWeight.Bold,
                                color = MaterialTheme.colorScheme.onSurface
                            )
                            Text(
                                text = "Videos caught by the internal browser",
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }

                    groupedEntries.forEach { (host, siteEntries) ->
                        item(key = "header_$host") {
                            Spacer(Modifier.height(4.dp))
                            SiteGroupHeader(host = host, count = siteEntries.size)
                        }

                        items(siteEntries, key = { it.id }) { video ->
                            DetectedVideoCard(
                                video = video,
                                onClick = { openQuickSheet(video) },
                                onCopyUrl = {
                                    val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                                    clipboard.setPrimaryClip(ClipData.newPlainText("URL", video.url))
                                    coroutineScope.launch {
                                        snackbarHostState.showSnackbar("Link copied")
                                    }
                                },
                                onShareUrl = {
                                    val shareIntent = Intent(Intent.ACTION_SEND).apply {
                                        type = "text/plain"
                                        putExtra(Intent.EXTRA_TEXT, video.url)
                                    }
                                    context.startActivity(Intent.createChooser(shareIntent, "Share link"))
                                },
                                onOpenPageInBrowser = {
                                    onOpenInBrowser(video.pageUrl)
                                },
                                onRemove = {
                                    coroutineScope.launch {
                                        dao.deleteById(video.id)
                                        val result = snackbarHostState.showSnackbar(
                                            message = "Removed",
                                            actionLabel = "Undo",
                                            duration = SnackbarDuration.Long
                                        )
                                        if (result == SnackbarResult.ActionPerformed) {
                                            dao.upsertCapture(video)
                                        }
                                    }
                                }
                            )
                        }
                    }
                }
            }
        }
    }

    if (quickSheet.isOpen && quickSheet.selectedVideo != null) {
        val entry = quickSheet.selectedVideo!!
        val isNewPipeEntry = entry.kind == CaptureKind.PAGE && MediaDetector.isNewPipeStreamPage(entry.url)
        val activeTab = if (quickSheet.selectedTabName == QuickTab.AUDIO.name) QuickTab.AUDIO else QuickTab.VIDEO
        QuickDownloadSheet(
            origin = SheetOrigin.DETECTED,
            fetchResult = quickSheet.fetchResult,
            routeError = quickSheet.routeError,
            isLoading = quickSheet.isLoading,
            retryStatus = quickSheet.retryStatus,
            sourceUrl = entry.url,
            placeholderTitle = entry.displayTitle,
            placeholderThumb = entry.posterUrl,
            sourceLabel = "from ${entry.host}",
            multiAudioEnabled = settings.multiAudioTrackEnabled,
            initialTab = activeTab,
            initialSelectedStreamId = quickSheet.selectedStreamId,
            isNewPipeBrowserEntry = isNewPipeEntry,
            onTabChanged = { tab ->
                sheetViewModel.setSelection(tabName = tab.name)
                coroutineScope.launch { app.settingsRepository.setLastQuickTab(tab.name) }
            },
            onDownload = { selection, outputContainer, result ->
                sheetViewModel.dismiss()
                val item = DownloadItem(
                    id = UUID.randomUUID().toString(),
                    title = result.pageTitle ?: entry.displayTitle,
                    thumbnailUrl = result.thumbnailUrl ?: entry.posterUrl,
                    sourceUrl = entry.url,
                    selection = selection,
                    headers = result.headers,
                    status = DownloadStatus.QUEUED,
                    outputContainer = outputContainer,
                    durationMs = result.durationMs ?: entry.durationMs,
                )
                startDownload(item)
            },
            onMoreOptions = { tab, chosenStream, selectedAudioIds, result ->
                sheetViewModel.setSelection(tabName = tab.name, streamId = chosenStream?.id)
                onNavigateToFetchResults(
                    FetchHandoff(
                        result = result,
                        initialTab = tab.name,
                        preselectedStreamId = chosenStream?.id,
                        preselectedAudioIds = selectedAudioIds,
                        fromShare = false,
                    )
                )
            },
            onOpenInBrowser = {
                sheetViewModel.dismiss()
                onOpenInBrowser(entry.pageUrl)
            },
            onRetry = { resolveEntry(entry) },
            onRetryWithCookies = { resolveEntry(entry, forceCookies = true) },
            onTryDirect = { resolveEntry(entry, forceDirect = true) },
            onCheckUpdates = {
                sheetViewModel.dismiss()
                onNavigateToUpdates()
            },
            onDismiss = { sheetViewModel.dismiss() },
        )
    }
}

private val SITE_TILE_COLORS = listOf(
    Color(0xFF2B6FE0),
    Color(0xFFC62828),
    Color(0xFFAD1457),
    Color(0xFF5B47FF),
    Color(0xFF00796B),
    Color(0xFFE65100),
)

@Composable
private fun SiteGroupHeader(host: String, count: Int) {
    val chips = LocalChipPalette.current
    val letter = host.removePrefix("www.").firstOrNull()?.uppercaseChar()?.toString() ?: "W"
    val tileColor = remember(host) {
        val idx = (host.hashCode().absoluteValue) % SITE_TILE_COLORS.size
        SITE_TILE_COLORS[idx]
    }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .height(40.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Box(
            modifier = Modifier
                .size(32.dp)
                .clip(RoundedCornerShape(10.dp))
                .background(tileColor),
            contentAlignment = Alignment.Center
        ) {
            Text(
                text = letter,
                color = Color.White,
                fontWeight = FontWeight.Bold,
                fontSize = 14.sp
            )
        }

        Spacer(modifier = Modifier.width(10.dp))

        Text(
            text = host,
            style = MaterialTheme.typography.bodyLarge.copy(fontWeight = FontWeight.Bold),
            color = MaterialTheme.colorScheme.onSurface,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )

        Spacer(modifier = Modifier.width(8.dp))

        PillChip(
            text = if (count == 1) "1 video" else "$count videos",
            backgroundColor = chips.neutralFill,
            contentColor = chips.neutralText,
        )
    }
}

@Composable
private fun DetectedVideoCard(
    video: CapturedVideo,
    onClick: () -> Unit,
    onCopyUrl: () -> Unit,
    onShareUrl: () -> Unit,
    onOpenPageInBrowser: () -> Unit,
    onRemove: () -> Unit
) {
    var showMenu by remember { mutableStateOf(false) }
    val chips = LocalChipPalette.current

    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(20.dp))
            .clickable(onClick = onClick),
        shape = RoundedCornerShape(20.dp),
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline)
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(12.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            // Thumbnail 88 x 56 dp, 14 dp radius
            Box(
                modifier = Modifier
                    .size(width = 88.dp, height = 56.dp)
                    .clip(RoundedCornerShape(14.dp))
                    .background(ThumbnailGradient),
                contentAlignment = Alignment.Center
            ) {
                if (!video.posterUrl.isNullOrEmpty()) {
                    AsyncImage(
                        model = video.posterUrl,
                        contentDescription = null,
                        contentScale = ContentScale.Crop,
                        modifier = Modifier.fillMaxSize()
                    )
                }
                Box(
                    modifier = Modifier
                        .size(24.dp)
                        .clip(CircleShape)
                        .background(Color.White.copy(alpha = 0.88f)),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = Icons.Filled.PlayArrow,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(15.dp)
                    )
                }

                video.durationMs?.takeIf { it > 0 }?.let { ms ->
                    val totalSec = ms / 1000
                    val min = totalSec / 60
                    val sec = totalSec % 60
                    Box(
                        modifier = Modifier
                            .align(Alignment.BottomEnd)
                            .padding(4.dp)
                            .clip(RoundedCornerShape(4.dp))
                            .background(Color.Black.copy(alpha = 0.72f))
                            .padding(horizontal = 4.dp, vertical = 1.dp)
                    ) {
                        Text(
                            text = String.format(java.util.Locale.US, "%d:%02d", min, sec),
                            color = Color.White,
                            fontSize = 9.sp,
                            fontWeight = FontWeight.SemiBold,
                        )
                    }
                }
            }

            Spacer(modifier = Modifier.width(12.dp))

            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = video.displayTitle,
                    style = MaterialTheme.typography.bodyLarge.copy(fontWeight = FontWeight.Bold),
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )

                Spacer(modifier = Modifier.height(2.dp))

                val cleanUrl = video.url.removePrefix("https://").removePrefix("http://")
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(
                        imageVector = Icons.Filled.Link,
                        contentDescription = null,
                        modifier = Modifier.size(11.dp),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Spacer(modifier = Modifier.width(3.dp))
                    Text(
                        text = cleanUrl,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        fontSize = 11.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }

                Spacer(modifier = Modifier.height(5.dp))

                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    // Kind chip (HLS, DASH, MP4, WEBM, Page)
                    PillChip(
                        text = video.kindChipText(),
                        backgroundColor = chips.neutralFill,
                        contentColor = chips.neutralText,
                    )

                    // Stream chip (§4.5): "{n} streams" once resolved
                    if (video.resolveState == ResolveState.OK && video.streamCount > 0) {
                        PillChip(
                            text = video.streamCountLabel(),
                            backgroundColor = chips.neutralFill,
                            contentColor = chips.neutralText,
                        )
                    } else if (video.resolveState == ResolveState.PENDING) {
                        PillChip(
                            text = "Reading...",
                            backgroundColor = chips.neutralFill,
                            contentColor = chips.neutralText,
                        )
                    }

                    // Protected chip (Warning pair)
                    if (video.drm) {
                        PillChip(
                            text = "Protected",
                            backgroundColor = chips.warningFill,
                            contentColor = chips.warningText,
                        )
                    }
                }
            }

            Box {
                IconButton(
                    onClick = { showMenu = true },
                    modifier = Modifier.size(36.dp)
                ) {
                    Icon(
                        imageVector = Icons.Filled.MoreVert,
                        contentDescription = "More options",
                        tint = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }

                DropdownMenu(
                    expanded = showMenu,
                    onDismissRequest = { showMenu = false },
                    modifier = Modifier.width(200.dp)
                ) {
                    DropdownMenuItem(
                        text = { Text("Copy URL") },
                        leadingIcon = { Icon(Icons.Filled.ContentCopy, contentDescription = null, modifier = Modifier.size(20.dp)) },
                        onClick = { showMenu = false; onCopyUrl() }
                    )
                    DropdownMenuItem(
                        text = { Text("Share link") },
                        leadingIcon = { Icon(Icons.Filled.Share, contentDescription = null, modifier = Modifier.size(20.dp)) },
                        onClick = { showMenu = false; onShareUrl() }
                    )
                    DropdownMenuItem(
                        text = { Text("Open page in browser") },
                        leadingIcon = { Icon(Icons.Filled.Public, contentDescription = null, modifier = Modifier.size(20.dp)) },
                        onClick = { showMenu = false; onOpenPageInBrowser() }
                    )
                    DropdownMenuItem(
                        text = { Text("Remove from list", color = MaterialTheme.colorScheme.error) },
                        leadingIcon = {
                            Icon(Icons.Filled.Delete, contentDescription = null, tint = MaterialTheme.colorScheme.error, modifier = Modifier.size(20.dp))
                        },
                        onClick = { showMenu = false; onRemove() }
                    )
                }
            }
        }
    }
}

@Composable
private fun EmptyDetectedState(onOpenBrowser: () -> Unit) {
    val actionGradient = LocalActionGradient.current
    Box(
        modifier = Modifier
            .fillMaxSize()
            .padding(24.dp),
        contentAlignment = Alignment.Center
    ) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center
        ) {
            Box(
                modifier = Modifier
                    .size(64.dp)
                    .clip(CircleShape)
                    .background(actionGradient),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = Icons.Outlined.Radar,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onPrimary,
                    modifier = Modifier.size(32.dp)
                )
            }

            Spacer(modifier = Modifier.height(20.dp))

            Text(
                text = "No videos detected yet",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold
            )

            Spacer(modifier = Modifier.height(8.dp))

            Text(
                text = "Open a page in the browser and play a video. It will show up here.",
                style = MaterialTheme.typography.bodyLarge,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center
            )

            Spacer(modifier = Modifier.height(24.dp))

            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(52.dp)
                    .clip(CircleShape)
                    .background(actionGradient)
                    .clickable(onClick = onOpenBrowser),
                contentAlignment = Alignment.Center
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(
                        imageVector = Icons.Filled.Public,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onPrimary,
                        modifier = Modifier.size(20.dp)
                    )
                    Spacer(Modifier.width(8.dp))
                    Text(
                        text = "Open in Browser",
                        color = MaterialTheme.colorScheme.onPrimary,
                        fontWeight = FontWeight.SemiBold,
                        fontSize = 15.sp
                    )
                }
            }
        }
    }
}
