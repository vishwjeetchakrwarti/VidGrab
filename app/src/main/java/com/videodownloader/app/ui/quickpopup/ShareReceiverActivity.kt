package com.videodownloader.app.ui.quickpopup

import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Warning
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.lifecycleScope
import com.videodownloader.app.MainActivity
import com.videodownloader.app.VideoDownloaderApp
import com.videodownloader.app.data.analytics.AnalyticsTracker
import com.videodownloader.app.data.engine.PlaylistEngine
import com.videodownloader.app.data.engine.PlaylistSessionState
import com.videodownloader.app.data.engine.RouteResult
import com.videodownloader.app.data.engine.YtDlpEngine
import com.videodownloader.app.data.model.*
import com.videodownloader.app.ui.components.rememberDownloadStarter
import com.videodownloader.app.ui.theme.LocalChipPalette
import com.videodownloader.app.ui.theme.VideoDownloaderTheme
import kotlinx.coroutines.launch
import java.util.UUID

/**
 * Translucent activity implementing V4 §4.4 Share-Intent Flow:
 * - No share chooser: Quick Download sheet opens immediately and starts the router.
 * - Reads Activity.getReferrer() for "from {App}" (falling back to "from {host}").
 * - When no stream is found, offers "Open in Internal Browser" (unless link is media/manifest).
 * - "More Options" launches FetchResults while keeping this activity below so Back returns
 *   with the tab and selection preserved.
 */
class ShareReceiverActivity : ComponentActivity() {

    private var sharedUrl: String? = null
    private var sourceAppLabel: String? = null

    private val moreOptionsLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK) {
            finish()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        parseIntent(intent)
        sourceAppLabel = resolveReferrerLabel()
        renderContent()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        parseIntent(intent)
        sourceAppLabel = resolveReferrerLabel()
        renderContent()
    }

    private fun parseIntent(intent: Intent?) {
        val textCandidates = listOfNotNull(
            intent?.getStringExtra(Intent.EXTRA_TEXT),
            intent?.getCharSequenceExtra(Intent.EXTRA_TEXT)?.toString(),
            intent?.getStringExtra(Intent.EXTRA_STREAM),
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                intent?.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)?.toString()
            } else {
                @Suppress("DEPRECATION")
                intent?.getParcelableExtra<Uri>(Intent.EXTRA_STREAM)?.toString()
            },
            intent?.dataString,
            intent?.getStringExtra("url"),
        )
        sharedUrl = textCandidates.firstNotNullOfOrNull { extractUrl(it) }
    }

    private fun resolveReferrerLabel(): String? {
        val ref = referrer ?: return null
        if (ref.scheme != "android-app") return null
        val pkg = ref.host ?: return null
        if (pkg == packageName || pkg == "com.videodownloader.app") return null
        return runCatching {
            val ai = packageManager.getApplicationInfo(pkg, 0)
            packageManager.getApplicationLabel(ai).toString().takeIf { it.isNotBlank() }
        }.getOrNull()
    }

    private fun renderContent() {
        val app = application as VideoDownloaderApp

        setContent {
            val settings by app.settingsRepository.settingsFlow.collectAsState(initial = AppSettings())
            val targetUrl = sharedUrl

            VideoDownloaderTheme(darkTheme = settings.darkThemeEnabled) {
                val snackbarHostState = remember { SnackbarHostState() }
                var fetchResult by remember { mutableStateOf<FetchResult?>(null) }
                var routeError by remember { mutableStateOf<RouteResult?>(null) }
                var isFetching by remember { mutableStateOf(false) }
                var retryStatus by remember { mutableStateOf<Pair<Int, Int>?>(null) }
                var selectedTab by remember(settings.lastQuickTab) {
                    mutableStateOf(
                        if (settings.lastQuickTab == "AUDIO") QuickTab.AUDIO else QuickTab.VIDEO
                    )
                }

                val startDownload = rememberDownloadStarter(
                    snackbarHostState = snackbarHostState,
                    onEnqueued = {
                        Toast.makeText(this@ShareReceiverActivity, "Added to downloads", Toast.LENGTH_SHORT).show()
                        finish()
                    }
                )

                fun openPlaylistInApp(playlistUrl: String) {
                    val session = PlaylistSessionState.pending(playlistUrl, RequestHeaders(), fromShare = true)
                    app.playlistSessions[session.id] = session
                    val mainIntent = Intent(this@ShareReceiverActivity, MainActivity::class.java).apply {
                        flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
                        putExtra("playlist_session_id", session.id)
                        putExtra("from_share", true)
                    }
                    startActivity(mainIntent)
                    finish()
                }

                fun runRouter(url: String, forceDirect: Boolean = false) {
                    if (!forceDirect && PlaylistEngine.isPlaylistUrl(url)) {
                        openPlaylistInApp(url)
                        return
                    }
                    if (isFetching) return
                    isFetching = true
                    routeError = null
                    retryStatus = null
                        lifecycleScope.launch {
                            AnalyticsTracker.logFetchAttempt(origin = "share", url = url)
                            try {
                                val res = app.downloadRouter.fetch(
                                    url = url,
                                    headers = RequestHeaders(),
                                    forceDirect = forceDirect,
                                    maxRetries = 2,
                                    multiAudioEnabled = settings.multiAudioTrackEnabled,
                                    sponsorBlockEnabled = settings.sponsorBlockEnabled,
                                    onRetry = { attempt, max ->
                                        retryStatus = attempt to max
                                    }
                                )
                                when (res) {
                                    is RouteResult.PlaylistDetected -> {
                                        AnalyticsTracker.logFetchResult("share", url, "playlist")
                                        openPlaylistInApp(res.url)
                                    }
                                    is RouteResult.Fetched -> {
                                        AnalyticsTracker.logFetchResult("share", url, "success", res.result.reportedStreamCount)
                                        fetchResult = res.result
                                        routeError = null
                                    }
                                    else -> {
                                        AnalyticsTracker.logFetchResult("share", url, res::class.simpleName ?: "error")
                                        fetchResult = null
                                        routeError = res
                                    }
                                }
                            } catch (e: kotlinx.coroutines.CancellationException) {
                                throw e
                            } catch (e: Throwable) {
                                AnalyticsTracker.logFetchResult("share", url, "throwable")
                                routeError = RouteResult.ExtractorError(e.message ?: "Failed to fetch streams")
                            } finally {
                                isFetching = false
                                retryStatus = null
                            }
                        }
                }

                LaunchedEffect(targetUrl) {
                    if (!targetUrl.isNullOrBlank() && fetchResult == null && !isFetching && routeError == null) {
                        if (PlaylistEngine.isPlaylistUrl(targetUrl)) {
                            openPlaylistInApp(targetUrl)
                        } else {
                            runRouter(targetUrl)
                        }
                    }
                }

                BackHandler { finish() }

                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(Color.Black.copy(alpha = 0.4f))
                        .clickable(
                            interactionSource = remember { MutableInteractionSource() },
                            indication = null,
                        ) { finish() },
                    contentAlignment = Alignment.BottomCenter
                ) {
                    SnackbarHost(
                        hostState = snackbarHostState,
                        modifier = Modifier
                            .align(Alignment.BottomCenter)
                            .padding(bottom = 16.dp)
                    )

                    if (targetUrl.isNullOrBlank()) {
                        NoLinkBottomCard(onClose = { finish() })
                    } else {
                        val isMediaFile = remember(targetUrl) { isDirectMediaOrManifest(targetUrl) }
                        val hostFallback = remember(targetUrl) {
                            runCatching { Uri.parse(targetUrl).host }.getOrNull().orEmpty()
                        }
                        val sourceCaption = remember(sourceAppLabel, hostFallback) {
                            val name = sourceAppLabel ?: hostFallback.ifBlank { "Shared link" }
                            "from $name"
                        }

                        QuickDownloadSheet(
                            origin = SheetOrigin.SHARE,
                            fetchResult = fetchResult,
                            routeError = routeError,
                            isLoading = isFetching,
                            retryStatus = retryStatus,
                            sourceUrl = targetUrl,
                            sourceLabel = sourceCaption,
                            multiAudioEnabled = settings.multiAudioTrackEnabled,
                            initialTab = selectedTab,
                            isMediaOrManifestUrl = isMediaFile,
                            onTabChanged = { tab ->
                                selectedTab = tab
                                lifecycleScope.launch {
                                    app.settingsRepository.setLastQuickTab(tab.name)
                                }
                            },
                            onDownload = { selection, outputContainer, result ->
                                val item = DownloadItem(
                                    id = UUID.randomUUID().toString(),
                                    title = result.pageTitle ?: "Video",
                                    thumbnailUrl = result.thumbnailUrl,
                                    sourceUrl = targetUrl,
                                    selection = selection,
                                    headers = result.headers,
                                    status = DownloadStatus.QUEUED,
                                    outputContainer = outputContainer,
                                    durationMs = result.durationMs,
                                )
                                startDownload(item)
                            },
                            onMoreOptions = { tab, chosenStream, selectedAudioIds, result ->
                                val fetchId = UUID.randomUUID().toString()
                                app.fetchResultCache[fetchId] = FetchHandoff(
                                    result = result,
                                    initialTab = tab.name,
                                    preselectedStreamId = chosenStream?.id,
                                    preselectedAudioIds = selectedAudioIds,
                                    fromShare = true,
                                )
                                val intent = Intent(this@ShareReceiverActivity, MainActivity::class.java).apply {
                                    putExtra("fetch_id", fetchId)
                                    putExtra("from_share", true)
                                }
                                moreOptionsLauncher.launch(intent)
                            },
                            onOpenInBrowser = {
                                val mainIntent = Intent(this@ShareReceiverActivity, MainActivity::class.java).apply {
                                    flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
                                    putExtra("browser_url", targetUrl)
                                    putExtra("from_share_error", true)
                                }
                                startActivity(mainIntent)
                                finish()
                            },
                            onRetry = { runRouter(targetUrl) },
                            onTryDirect = { runRouter(targetUrl, forceDirect = true) },
                            onCheckUpdates = {
                                val mainIntent = Intent(this@ShareReceiverActivity, MainActivity::class.java).apply {
                                    flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
                                    putExtra("open_updates", true)
                                }
                                startActivity(mainIntent)
                                finish()
                            },
                            onDismiss = { finish() },
                        )
                    }
                }
            }
        }
    }
}

internal fun extractUrl(text: String): String? {
    val sanitized = YtDlpEngine.sanitizeUrlInput(text)
    val regex = Regex("https?://[^\\s<>\"']+")
    return regex.find(sanitized)?.value?.trimEnd('.', ',', ')', ']')
}

/** §4.4: Tests 6, 7 or 8 applied to the shared URL (manifest or direct media file). */
internal fun isDirectMediaOrManifest(url: String): Boolean {
    val lower = url.lowercase()
    if (lower.contains(".m3u8") || lower.contains(".mpd")) return true
    val path = try { Uri.parse(url).path?.lowercase() ?: "" } catch (_: Exception) { "" }
    val extensions = listOf(
        ".mp4", ".m4v", ".webm", ".mkv", ".mov", ".flv", ".3gp",
        ".mp3", ".m4a", ".aac", ".ogg", ".opus", ".wav", ".flac"
    )
    return extensions.any { path.endsWith(it) }
}

@Composable
private fun NoLinkBottomCard(onClose: () -> Unit) {
    val chips = LocalChipPalette.current
    Surface(
        shape = RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp),
        color = MaterialTheme.colorScheme.surface,
        modifier = Modifier
            .fillMaxWidth()
            .clickable(enabled = false) {}
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(24.dp)
                .navigationBarsPadding(),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Box(
                modifier = Modifier
                    .size(width = 36.dp, height = 4.dp)
                    .clip(CircleShape)
                    .background(MaterialTheme.colorScheme.outline)
            )
            Spacer(Modifier.height(20.dp))
            Surface(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(20.dp),
                color = chips.errorFill,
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
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Warning,
                            contentDescription = null,
                            tint = chips.errorText
                        )
                    }
                    Spacer(Modifier.height(12.dp))
                    Text(
                        text = "No link found in what you shared",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold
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
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline)
            ) {
                Text("Close")
            }
        }
    }
}
