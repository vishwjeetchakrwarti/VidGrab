package com.videodownloader.app.ui.browser

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.net.Uri
import android.view.ViewGroup
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.input.key.*
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.viewmodel.compose.viewModel
import com.videodownloader.app.data.browser.BrowserCookieHelper
import com.videodownloader.app.data.browser.CaptureKind
import com.videodownloader.app.data.browser.CapturedVideo
import com.videodownloader.app.data.browser.MediaDetector
import com.videodownloader.app.data.engine.PlaylistEngine
import com.videodownloader.app.data.engine.PlaylistSessionState
import com.videodownloader.app.data.engine.RouteResult
import com.videodownloader.app.data.model.*
import com.videodownloader.app.service.DownloadForegroundService
import com.videodownloader.app.ui.components.rememberDownloadStarter
import com.videodownloader.app.ui.quickpopup.QuickDownloadSheet
import com.videodownloader.app.ui.quickpopup.QuickTab
import com.videodownloader.app.ui.quickpopup.SheetOrigin
import com.videodownloader.app.ui.theme.LocalActionGradient
import com.videodownloader.app.ui.theme.LocalChipPalette
import com.videodownloader.app.util.currentApp
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import java.util.UUID

@Composable
fun BrowserScreen(
    initialUrl: String? = null,
    onClose: () -> Unit,
    onNavigateToDownloads: () -> Unit,
    onNavigateToUpdates: () -> Unit = {},
    onNavigateToFetchResults: (FetchHandoff) -> Unit,
    onNavigateToPlaylistFetchResults: (String) -> Unit = {},
    viewModel: BrowserViewModel = viewModel()
) {
    val context = LocalContext.current
    val app = currentApp()
    val lifecycleOwner = LocalLifecycleOwner.current
    val uiState by viewModel.uiState.collectAsState()
    val quickSheet by viewModel.quickSheet.collectAsState()
    val settings by app.settingsRepository.settingsFlow.collectAsState(initial = AppSettings())
    val focusManager = LocalFocusManager.current
    val coroutineScope = rememberCoroutineScope()
    val json = remember { Json { ignoreUnknownKeys = true } }

    val isAddressEditing = uiState.isAddressEditing
    var addressFieldValue by remember { mutableStateOf(TextFieldValue(uiState.url)) }
    val focusRequester = remember { FocusRequester() }

    var showNothingFoundSheet by remember { mutableStateOf(false) }
    var showVideosFoundSheet by remember { mutableStateOf(false) }
    var showOverflowMenu by remember { mutableStateOf(false) }

    val snackbarHostState = remember { SnackbarHostState() }

    val startDownload = rememberDownloadStarter(
        snackbarHostState = snackbarHostState,
        onEnqueued = {
            coroutineScope.launch {
                val res = snackbarHostState.showSnackbar(
                    message = "Added to downloads",
                    actionLabel = "View",
                    duration = SnackbarDuration.Long,
                )
                if (res == SnackbarResult.ActionPerformed) {
                    onNavigateToDownloads()
                }
            }
        }
    )

    // Lifecycle pause/resume for active WebView (§3.6, §3.11)
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_PAUSE -> viewModel.session.onPauseActive()
                Lifecycle.Event.ON_RESUME -> viewModel.session.onResumeActive()
                else -> {}
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    // Fullscreen system bar hiding & landscape support (Rule B13)
    DisposableEffect(uiState.isFullscreen) {
        val activity = context as? Activity
        if (activity != null) {
            val controller = WindowCompat.getInsetsController(activity.window, activity.window.decorView)
            if (uiState.isFullscreen) {
                controller.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
                controller.hide(WindowInsetsCompat.Type.systemBars())
                activity.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR
            } else {
                controller.show(WindowInsetsCompat.Type.systemBars())
                activity.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
            }
        }
        onDispose {
            if (uiState.isFullscreen && activity != null) {
                val controller = WindowCompat.getInsetsController(activity.window, activity.window.decorView)
                controller.show(WindowInsetsCompat.Type.systemBars())
                activity.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
            }
        }
    }

    LaunchedEffect(initialUrl) {
        viewModel.initWithUrlIfNeeded(initialUrl)
    }

    LaunchedEffect(Unit) {
        viewModel.snackbarEvent.collect { action ->
            when (action) {
                is BrowserSnackbarAction.Plain -> {
                    snackbarHostState.showSnackbar(action.message, duration = SnackbarDuration.Long)
                }
                is BrowserSnackbarAction.UndoTab -> {
                    val res = snackbarHostState.showSnackbar(
                        message = action.message,
                        actionLabel = "Undo",
                        duration = SnackbarDuration.Long,
                    )
                    if (res == SnackbarResult.ActionPerformed) {
                        viewModel.undoClosedTab()
                    }
                }
                is BrowserSnackbarAction.UndoAllTabs -> {
                    val res = snackbarHostState.showSnackbar(
                        message = action.message,
                        actionLabel = "Undo",
                        duration = SnackbarDuration.Long,
                    )
                    if (res == SnackbarResult.ActionPerformed) {
                        viewModel.undoCloseAllTabs()
                    }
                }
            }
        }
    }

    LaunchedEffect(uiState.url, isAddressEditing) {
        if (!isAddressEditing) {
            addressFieldValue = TextFieldValue(uiState.url)
        } else if (uiState.url.isNotEmpty() && addressFieldValue.text == uiState.url) {
            // Select full URL when tapped (§4)
            addressFieldValue = TextFieldValue(uiState.url, TextRange(0, uiState.url.length))
        }
    }

    fun resolveForQuickSheet(
        entry: CapturedVideo?,
        pageUrl: String,
        forceCookies: Boolean = false,
        forceDirect: Boolean = false,
        autoRetriedCookies: Boolean = false,
    ) {
        val urlToFetch = entry?.url ?: pageUrl
        val headers = if (entry != null) {
            MediaDetector.buildRouterHeaders(entry, forceBrowserCookies = forceCookies)
        } else {
            MediaDetector.buildRouterHeadersForUrl(urlToFetch, pageUrl, forceBrowserCookies = forceCookies)
        }
        if (!forceDirect && PlaylistEngine.isPlaylistUrl(urlToFetch)) {
            viewModel.closeQuickSheet()
            val session = PlaylistSessionState.pending(urlToFetch, headers)
            app.playlistSessions[session.id] = session
            onNavigateToPlaylistFetchResults(session.id)
            return
        }
        viewModel.setQuickLoading(loading = true, retry = null)
        coroutineScope.launch {
            when (val res = app.downloadRouter.fetch(
                url = urlToFetch,
                headers = headers,
                forceDirect = forceDirect,
                maxRetries = 2,
                multiAudioEnabled = settings.multiAudioTrackEnabled,
                sponsorBlockEnabled = settings.sponsorBlockEnabled,
                onRetry = { a, m -> viewModel.setQuickRetryStatus(a to m) }
            )) {
                is RouteResult.PlaylistDetected -> {
                    viewModel.closeQuickSheet()
                    val session = PlaylistSessionState.pending(res.url, headers)
                    app.playlistSessions[session.id] = session
                    onNavigateToPlaylistFetchResults(session.id)
                }
                is RouteResult.Fetched -> {
                    val mergedHeaders = if (res.result.headers.hasAuthOrCookie() || !res.result.headers.userAgent.isNullOrBlank()) {
                        res.result.headers
                    } else {
                        headers
                    }
                    val resultWithHeaders = res.result.copy(headers = mergedHeaders)
                    viewModel.setQuickResult(resultWithHeaders, null)
                    if (entry == null) {
                        viewModel.recordManualPageFetch(pageUrl, resultWithHeaders)
                    }
                }
                is RouteResult.PermanentError -> {
                    if (res.isSignInOrAgeGate &&
                        !forceCookies &&
                        !autoRetriedCookies &&
                        BrowserCookieHelper.hasAuthCookiesForUrl(urlToFetch)
                    ) {
                        resolveForQuickSheet(
                            entry = entry,
                            pageUrl = pageUrl,
                            forceCookies = true,
                            forceDirect = forceDirect,
                            autoRetriedCookies = true,
                        )
                    } else {
                        viewModel.setQuickResult(null, res)
                    }
                }
                else -> {
                    viewModel.setQuickResult(null, res)
                }
            }
        }
    }

    fun openQuickSheetForEntry(entry: CapturedVideo, fromList: Boolean) {
        val defaultTab = if (settings.lastQuickTab == "AUDIO") QuickTab.AUDIO.name else QuickTab.VIDEO.name
        val cached = if (entry.isStreamsFresh()) {
            runCatching { json.decodeFromString<FetchResult>(entry.streamsJson!!) }.getOrNull()
        } else null
        val headers = MediaDetector.buildRouterHeaders(entry)
        viewModel.openQuickSheetForEntry(entry, fromList, cached, headers, defaultTab)
        if (cached == null) {
            resolveForQuickSheet(entry, entry.pageUrl)
        }
    }

    fun openQuickSheetForPageFetch(pageUrl: String) {
        val defaultTab = if (settings.lastQuickTab == "AUDIO") QuickTab.AUDIO.name else QuickTab.VIDEO.name
        viewModel.openQuickSheetForPageFetch(pageUrl, defaultTab)
        resolveForQuickSheet(null, pageUrl)
    }

    BackHandler {
        if (isAddressEditing) {
            viewModel.setAddressEditing(false)
            focusManager.clearFocus()
        } else if (!viewModel.goBack()) {
            onClose()
        }
    }

    Scaffold(
        snackbarHost = {
            SnackbarHost(
                hostState = snackbarHostState,
                modifier = Modifier.padding(bottom = 16.dp)
            )
        },
        topBar = {
            if (!uiState.isFullscreen && !uiState.isTabSwitcherOpen) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(MaterialTheme.colorScheme.surface)
                        .statusBarsPadding()
                ) {
                    Surface(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(56.dp),
                        color = MaterialTheme.colorScheme.surface,
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxSize()
                                .padding(horizontal = 4.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            IconButton(
                                onClick = {
                                    if (!viewModel.goBack()) {
                                        onClose()
                                    }
                                },
                                modifier = Modifier.size(48.dp)
                            ) {
                                Icon(
                                    imageVector = Icons.Filled.Close,
                                    contentDescription = "Close browser",
                                    tint = MaterialTheme.colorScheme.onSurface
                                )
                            }

                            val uri = try { Uri.parse(uiState.url) } catch (_: Exception) { null }
                            val isHttps = uri?.scheme?.equals("https", ignoreCase = true) == true
                            val hostDisplay = uri?.host ?: uiState.url
                            val chips = LocalChipPalette.current

                            Box(
                                modifier = Modifier
                                    .weight(1f)
                                    .height(44.dp)
                                    .clip(CircleShape)
                                    .background(MaterialTheme.colorScheme.surfaceVariant)
                                    .then(
                                        if (isAddressEditing) {
                                            Modifier.border(2.dp, MaterialTheme.colorScheme.primary, CircleShape)
                                        } else Modifier
                                    )
                                    .clickable {
                                        addressFieldValue = TextFieldValue(
                                            text = uiState.url,
                                            selection = TextRange(0, uiState.url.length)
                                        )
                                        viewModel.setAddressEditing(true)
                                    }
                                    .padding(horizontal = 12.dp),
                                contentAlignment = Alignment.CenterStart
                            ) {
                                if (isAddressEditing) {
                                    Row(
                                        modifier = Modifier.fillMaxSize(),
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        Box(modifier = Modifier.weight(1f)) {
                                            if (addressFieldValue.text.isEmpty()) {
                                                Text(
                                                    text = "Search or enter link",
                                                    style = MaterialTheme.typography.bodyMedium,
                                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                                )
                                            }
                                            BasicTextField(
                                                value = addressFieldValue,
                                                onValueChange = { addressFieldValue = it },
                                                modifier = Modifier
                                                    .fillMaxWidth()
                                                    .focusRequester(focusRequester)
                                                    .onKeyEvent { keyEvent ->
                                                        if (keyEvent.type == KeyEventType.KeyUp &&
                                                            (keyEvent.key == Key.Enter || keyEvent.key == Key.NumPadEnter)
                                                        ) {
                                                            focusManager.clearFocus()
                                                            viewModel.loadInput(addressFieldValue.text)
                                                            true
                                                        } else false
                                                    },
                                                textStyle = TextStyle(
                                                    color = MaterialTheme.colorScheme.onSurface,
                                                    fontSize = 15.sp
                                                ),
                                                singleLine = true,
                                                cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
                                                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Go),
                                                keyboardActions = KeyboardActions(onGo = {
                                                    focusManager.clearFocus()
                                                    viewModel.loadInput(addressFieldValue.text)
                                                })
                                            )
                                        }

                                        if (addressFieldValue.text.isNotEmpty()) {
                                            IconButton(
                                                onClick = { addressFieldValue = TextFieldValue("") },
                                                modifier = Modifier.size(32.dp)
                                            ) {
                                                Icon(
                                                    imageVector = Icons.Filled.Clear,
                                                    contentDescription = "Clear",
                                                    modifier = Modifier.size(16.dp),
                                                    tint = MaterialTheme.colorScheme.onSurfaceVariant
                                                )
                                            }
                                        }
                                    }

                                    LaunchedEffect(Unit) {
                                        focusRequester.requestFocus()
                                    }
                                } else {
                                    Row(
                                        verticalAlignment = Alignment.CenterVertically,
                                        modifier = Modifier.fillMaxWidth()
                                    ) {
                                        if (uiState.url.isNotEmpty()) {
                                            Icon(
                                                imageVector = if (isHttps) Icons.Filled.Lock else Icons.Filled.LockOpen,
                                                contentDescription = null,
                                                modifier = Modifier.size(16.dp),
                                                tint = if (isHttps) chips.successText else chips.warningText
                                            )
                                            Spacer(modifier = Modifier.width(8.dp))
                                            Text(
                                                text = hostDisplay.ifEmpty { "Search or enter link" },
                                                style = MaterialTheme.typography.bodyLarge,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis,
                                                color = MaterialTheme.colorScheme.onSurface
                                            )
                                        } else {
                                            Icon(
                                                imageVector = Icons.Filled.Search,
                                                contentDescription = null,
                                                modifier = Modifier.size(16.dp),
                                                tint = MaterialTheme.colorScheme.onSurfaceVariant
                                            )
                                            Spacer(modifier = Modifier.width(8.dp))
                                            Text(
                                                text = "Search or enter link",
                                                style = MaterialTheme.typography.bodyLarge,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant
                                            )
                                        }
                                    }
                                }
                            }

                            // Download icon with session video count (§4, §4.9)
                            DownloadIconWithCount(
                                count = uiState.entryCount,
                                onClick = {
                                    when {
                                        uiState.entryCount <= 0 -> showNothingFoundSheet = true
                                        uiState.entryCount == 1 -> {
                                            uiState.sessionEntries.firstOrNull()?.let {
                                                openQuickSheetForEntry(it, fromList = false)
                                            }
                                        }
                                        else -> showVideosFoundSheet = true
                                    }
                                },
                                modifier = Modifier.padding(horizontal = 2.dp)
                            )

                            // Tabs button (§4, §3.11): 48 dp touch target, 24 dp rounded square outline
                            BrowserTabsButton(
                                count = uiState.tabCount,
                                onClick = { viewModel.openTabSwitcher() },
                            )

                            Box {
                                IconButton(
                                    onClick = { showOverflowMenu = true },
                                    modifier = Modifier.size(48.dp)
                                ) {
                                    Icon(
                                        imageVector = Icons.Filled.MoreVert,
                                        contentDescription = "More options",
                                        tint = MaterialTheme.colorScheme.onSurface
                                    )
                                }

                                BrowserOverflowMenu(
                                    expanded = showOverflowMenu,
                                    onDismissRequest = { showOverflowMenu = false },
                                    canGoForward = uiState.canGoForward,
                                    isDesktopMode = uiState.isDesktopMode,
                                    blockAdsEnabled = uiState.blockAdsEnabled,
                                    blockedOnPage = uiState.blockedOnPage,
                                    onForward = { viewModel.goForward() },
                                    onReload = { viewModel.reload() },
                                    onNewTab = { viewModel.newTab() },
                                    onFetchThisPage = {
                                        if (uiState.url.isNotEmpty()) {
                                            openQuickSheetForPageFetch(uiState.url)
                                        }
                                    },
                                    onToggleDesktop = { viewModel.toggleDesktopMode() },
                                    onToggleBlockAds = { viewModel.toggleBlockAds() },
                                    onCopyLink = {
                                        val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                                        clipboard.setPrimaryClip(ClipData.newPlainText("URL", uiState.url))
                                        viewModel.emitSnackbar("Link copied")
                                    },
                                    onShareLink = {
                                        if (uiState.url.isNotEmpty()) {
                                            val shareIntent = Intent(Intent.ACTION_SEND).apply {
                                                type = "text/plain"
                                                putExtra(Intent.EXTRA_TEXT, uiState.url)
                                            }
                                            context.startActivity(Intent.createChooser(shareIntent, "Share link"))
                                        }
                                    },
                                    onOpenInExternalBrowser = {
                                        if (uiState.url.isNotEmpty()) {
                                            val browserIntent = Intent(Intent.ACTION_VIEW, Uri.parse(uiState.url))
                                            context.startActivity(browserIntent)
                                        }
                                    }
                                )
                            }
                        }
                    }

                    HorizontalDivider(thickness = 1.dp, color = MaterialTheme.colorScheme.outline)

                    if (uiState.isLoading && uiState.progress in 1..99) {
                        LinearProgressIndicator(
                            progress = { uiState.progress / 100f },
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(2.dp),
                            color = MaterialTheme.colorScheme.primary,
                            trackColor = Color.Transparent
                        )
                    }
                }
            }
        }
    ) { innerPadding ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
        ) {
            if (uiState.isFullscreen && viewModel.fullscreenCustomView != null) {
                AndroidView(
                    factory = { viewModel.fullscreenCustomView!! },
                    modifier = Modifier.fillMaxSize()
                )
            } else {
                val activeWebView = viewModel.session.activeWebView()
                key(uiState.activeTabId, activeWebView) {
                    if (activeWebView != null) {
                        AndroidView(
                            factory = { ctx ->
                                viewModel.session.updateContext(ctx)
                                (activeWebView.parent as? ViewGroup)?.removeView(activeWebView)
                                activeWebView.apply {
                                    layoutParams = ViewGroup.LayoutParams(
                                        ViewGroup.LayoutParams.MATCH_PARENT,
                                        ViewGroup.LayoutParams.MATCH_PARENT
                                    )
                                }
                            },
                            modifier = Modifier.fillMaxSize()
                        )
                    }
                }

                if (uiState.url.isEmpty()) {
                    StartPageView(
                        onFocusAddress = { viewModel.setAddressEditing(true) }
                    )
                }

                uiState.error?.let { err ->
                    BrowserErrorView(
                        errorType = err,
                        errorMessage = uiState.errorMessage,
                        onRetry = { viewModel.reload() },
                        onGoBack = {
                            if (!viewModel.goBack()) {
                                onClose()
                            }
                        }
                    )
                }
            }

            AnimatedVisibility(
                visible = uiState.isTabSwitcherOpen,
                enter = fadeIn(tween(200)),
                exit = fadeOut(tween(200)),
            ) {
                TabSwitcherOverlay(
                    tabs = uiState.tabs,
                    onBack = { viewModel.closeTabSwitcher() },
                    onSelectTab = { viewModel.selectTab(it) },
                    onCloseTab = { viewModel.closeTabFromSwitcher(it) },
                    onNewTab = { viewModel.newTab() },
                    onCloseAllTabs = { viewModel.closeAllTabsFromSwitcher() },
                )
            }
        }
    }

    if (showNothingFoundSheet) {
        NothingFoundSheet(
            onDismiss = { showNothingFoundSheet = false },
            onFetchThisPage = {
                if (uiState.url.isNotEmpty()) {
                    openQuickSheetForPageFetch(uiState.url)
                }
            }
        )
    }

    if (showVideosFoundSheet) {
        VideosFoundSheet(
            entries = uiState.sessionEntries,
            onDismiss = { showVideosFoundSheet = false },
            onSelectVideo = { entry ->
                showVideosFoundSheet = false
                openQuickSheetForEntry(entry, fromList = true)
            }
        )
    }

    if (quickSheet.isOpen) {
        val entry = quickSheet.targetEntry
        val sheetUrl = quickSheet.targetUrl ?: uiState.url
        val host = entry?.host ?: runCatching { Uri.parse(sheetUrl).host }.getOrNull().orEmpty()
        val isNewPipeEntry = MediaDetector.isNewPipeStreamPage(sheetUrl)
        val activeTab = if (quickSheet.selectedTabName == QuickTab.AUDIO.name) QuickTab.AUDIO else QuickTab.VIDEO

        QuickDownloadSheet(
            origin = SheetOrigin.BROWSER,
            fetchResult = quickSheet.fetchResult,
            routeError = quickSheet.routeError,
            isLoading = quickSheet.isLoading,
            retryStatus = quickSheet.retryStatus,
            sourceUrl = sheetUrl,
            placeholderTitle = entry?.displayTitle ?: uiState.title.ifBlank { null },
            placeholderThumb = entry?.posterUrl,
            sourceLabel = if (host.isNotBlank()) "from $host" else "from Browser",
            multiAudioEnabled = settings.multiAudioTrackEnabled,
            initialTab = activeTab,
            initialSelectedStreamId = quickSheet.selectedStreamId,
            isNewPipeBrowserEntry = isNewPipeEntry,
            onTabChanged = { tab ->
                viewModel.setQuickSelection(tabName = tab.name)
                coroutineScope.launch { app.settingsRepository.setLastQuickTab(tab.name) }
            },
            onDownload = { selection, outputContainer, result ->
                viewModel.closeQuickSheet()
                val item = DownloadItem(
                    id = UUID.randomUUID().toString(),
                    title = result.pageTitle ?: entry?.displayTitle ?: "Video",
                    thumbnailUrl = result.thumbnailUrl ?: entry?.posterUrl,
                    sourceUrl = sheetUrl,
                    selection = selection,
                    headers = result.headers,
                    status = DownloadStatus.QUEUED,
                    outputContainer = outputContainer,
                    durationMs = result.durationMs ?: entry?.durationMs,
                )
                startDownload(item)
            },
            onMoreOptions = { tab, chosenStream, selectedAudioIds, result ->
                viewModel.setQuickSelection(tabName = tab.name, streamId = chosenStream?.id)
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
            onReloadPage = {
                viewModel.closeQuickSheet()
                viewModel.reload()
            },
            onRetry = {
                resolveForQuickSheet(entry, sheetUrl)
            },
            onRetryWithCookies = {
                resolveForQuickSheet(entry, sheetUrl, forceCookies = true)
            },
            onTryDirect = {
                resolveForQuickSheet(entry, sheetUrl, forceDirect = true)
            },
            onCheckUpdates = {
                viewModel.closeQuickSheet()
                onNavigateToUpdates()
            },
            onDismiss = {
                viewModel.closeQuickSheet()
                if (quickSheet.reopenVideosFoundOnBack && uiState.sessionEntries.size >= 2) {
                    showVideosFoundSheet = true
                }
            },
        )
    }
}

@Composable
private fun StartPageView(onFocusAddress: () -> Unit) {
    val actionGradient = LocalActionGradient.current
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
            .clickable(onClick = onFocusAddress)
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
                    imageVector = Icons.Filled.Public,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onPrimary,
                    modifier = Modifier.size(32.dp)
                )
            }

            Spacer(modifier = Modifier.height(20.dp))

            Text(
                text = "Open any video page",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold
            )

            Spacer(modifier = Modifier.height(8.dp))

            Text(
                text = "Type a link or search above. Play a video and VidGrab will catch it.",
                style = MaterialTheme.typography.bodyLarge,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center
            )
        }
    }
}

@Composable
private fun BrowserErrorView(
    errorType: BrowserErrorType,
    errorMessage: String?,
    onRetry: () -> Unit,
    onGoBack: () -> Unit
) {
    val chips = LocalChipPalette.current
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
            .padding(24.dp),
        contentAlignment = Alignment.Center
    ) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center
        ) {
            val icon = when (errorType) {
                BrowserErrorType.OFFLINE -> Icons.Filled.CloudOff
                BrowserErrorType.INVALID_CERTIFICATE -> Icons.Filled.GppBad
                BrowserErrorType.PAGE_ERROR -> Icons.Filled.Error
            }

            val title = when (errorType) {
                BrowserErrorType.OFFLINE -> "No internet connection"
                BrowserErrorType.INVALID_CERTIFICATE -> "This connection isn't private"
                BrowserErrorType.PAGE_ERROR -> "Couldn't open this page"
            }

            val body = when (errorType) {
                BrowserErrorType.OFFLINE -> "Check your connection and try again."
                BrowserErrorType.INVALID_CERTIFICATE -> "The site's security certificate can't be trusted, so VidGrab won't open it."
                BrowserErrorType.PAGE_ERROR -> errorMessage ?: "An error occurred while loading the page."
            }

            Box(
                modifier = Modifier
                    .size(64.dp)
                    .clip(CircleShape)
                    .background(chips.errorFill),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = icon,
                    contentDescription = null,
                    tint = chips.errorText,
                    modifier = Modifier.size(32.dp)
                )
            }

            Spacer(modifier = Modifier.height(20.dp))

            Text(
                text = title,
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold
            )

            Spacer(modifier = Modifier.height(8.dp))

            Text(
                text = body,
                style = MaterialTheme.typography.bodyLarge,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center
            )

            Spacer(modifier = Modifier.height(24.dp))

            if (errorType == BrowserErrorType.INVALID_CERTIFICATE) {
                OutlinedButton(
                    onClick = onGoBack,
                    modifier = Modifier.height(48.dp)
                ) {
                    Text("Go back")
                }
            } else {
                OutlinedButton(
                    onClick = onRetry,
                    modifier = Modifier.height(48.dp)
                ) {
                    Text("Retry")
                }
            }
        }
    }
}

@Composable
private fun BrowserTabsButton(
    count: Int,
    onClick: () -> Unit,
) {
    val label = count.coerceIn(1, 10).toString()
    val a11y = if (count == 1) "1 tab" else "$count tabs"
    IconButton(
        onClick = onClick,
        modifier = Modifier
            .size(48.dp)
            .semantics { contentDescription = a11y }
    ) {
        Box(
            modifier = Modifier
                .size(24.dp)
                .border(
                    width = 2.dp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    shape = RoundedCornerShape(6.dp),
                ),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                text = label,
                style = MaterialTheme.typography.labelSmall.copy(
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Bold,
                    fontFeatureSettings = "tnum",
                ),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
            )
        }
    }
}
