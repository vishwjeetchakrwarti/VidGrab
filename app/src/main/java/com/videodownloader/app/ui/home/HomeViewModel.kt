package com.videodownloader.app.ui.home

import android.net.Uri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.videodownloader.app.VideoDownloaderApp
import com.videodownloader.app.data.analytics.AnalyticsTracker
import com.videodownloader.app.data.engine.DownloadRouter
import com.videodownloader.app.data.engine.PlaylistCheckResult
import com.videodownloader.app.data.engine.PlaylistEngine
import com.videodownloader.app.data.engine.PlaylistSessionState
import com.videodownloader.app.data.engine.RouteResult
import com.videodownloader.app.data.engine.YtDlpEngine
import com.videodownloader.app.data.model.CustomHeader
import com.videodownloader.app.data.model.FetchHandoff
import com.videodownloader.app.data.model.RequestHeaders
import com.videodownloader.app.data.repository.SettingsRepository
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import java.util.UUID

data class CustomHeaderRow(val key: String = "", val value: String = "")

data class HomeUiState(
    val url: String = "",
    val advancedExpanded: Boolean = false,
    val origin: String = "",
    val referer: String = "",
    val userAgent: String = "",
    val cookie: String = "",
    val customHeaders: List<CustomHeaderRow> = listOf(CustomHeaderRow()),
    val isFetching: Boolean = false,
    val retryStatus: Pair<Int, Int>? = null,
    val invalidUrlError: Boolean = false,
    val shakeCounter: Int = 0,
    val routeError: RouteResult? = null,
    val openPlaylistSessionId: String? = null,
)

class HomeViewModel(
    private val app: VideoDownloaderApp,
    private val router: DownloadRouter,
    private val playlistEngine: PlaylistEngine,
    private val settingsRepository: SettingsRepository,
    private val fetchResultCache: MutableMap<String, FetchHandoff>,
) : ViewModel() {

    private val _uiState = MutableStateFlow(HomeUiState())
    val uiState: StateFlow<HomeUiState> = _uiState.asStateFlow()

    fun onUrlChanged(value: String) = _uiState.update {
        it.copy(url = YtDlpEngine.sanitizeUrlInput(value), invalidUrlError = false, routeError = null)
    }

    fun onToggleAdvanced() = _uiState.update { it.copy(advancedExpanded = !it.advancedExpanded) }
    fun onOriginChanged(v: String) = _uiState.update { it.copy(origin = v) }
    fun onRefererChanged(v: String) = _uiState.update { it.copy(referer = v) }
    fun onUserAgentChanged(v: String) = _uiState.update { it.copy(userAgent = v) }
    fun onCookieChanged(v: String) = _uiState.update { it.copy(cookie = v) }

    fun onAddHeaderRow() = _uiState.update { it.copy(customHeaders = it.customHeaders + CustomHeaderRow()) }
    fun onRemoveHeaderRow(index: Int) = _uiState.update {
        val next = it.customHeaders.toMutableList().apply { removeAt(index) }
        it.copy(customHeaders = next.ifEmpty { listOf(CustomHeaderRow()) })
    }
    fun onHeaderRowChanged(index: Int, key: String, value: String) = _uiState.update {
        it.copy(customHeaders = it.customHeaders.toMutableList().apply { set(index, CustomHeaderRow(key, value)) })
    }

    fun normalizeUrlForBrowserOrFetch(raw: String): String {
        val trimmed = YtDlpEngine.sanitizeUrlInput(raw).trim()
        if (trimmed.isEmpty()) return ""
        return if (!trimmed.startsWith("http://", ignoreCase = true) &&
            !trimmed.startsWith("https://", ignoreCase = true)
        ) {
            "https://$trimmed"
        } else {
            trimmed
        }
    }

    fun isValidUrlInput(raw: String): Boolean {
        val trimmed = YtDlpEngine.sanitizeUrlInput(raw).trim()
        if (trimmed.isEmpty()) return false
        if (trimmed.contains(" ")) return false
        return trimmed.contains(".") && !trimmed.endsWith(".")
    }

    fun onFetch(forceDirect: Boolean = false, onSuccess: (String) -> Unit) {
        val state = _uiState.value
        if (state.url.isBlank() || state.isFetching) return

        // Design §3: Invalid URL (contains spaces inside, or no dot) -> Error outline, "Enter a valid link", shake 8dp twice
        if (!isValidUrlInput(state.url)) {
            _uiState.update {
                it.copy(
                    invalidUrlError = true,
                    shakeCounter = it.shakeCounter + 1,
                    routeError = null,
                )
            }
            return
        }

        val normalized = normalizeUrlForBrowserOrFetch(state.url)
        val cleanedUrl = if (PlaylistEngine.isPlaylistUrl(normalized)) normalized else cleanVideoUrl(normalized)
        val headers = RequestHeaders(
            origin = YtDlpEngine.sanitizeUrlInput(state.origin).trim().ifBlank { null },
            referer = YtDlpEngine.sanitizeUrlInput(state.referer).trim().ifBlank { null },
            userAgent = YtDlpEngine.sanitizeCommandArg(state.userAgent).ifBlank { null },
            cookie = YtDlpEngine.sanitizeCommandArg(state.cookie).ifBlank { null },
            custom = state.customHeaders
                .map { CustomHeader(YtDlpEngine.sanitizeCommandArg(it.key).trim(), YtDlpEngine.sanitizeCommandArg(it.value)) }
                .filter { it.key.isNotBlank() },
        )

        if (!forceDirect && PlaylistEngine.isPlaylistUrl(cleanedUrl)) {
            val session = PlaylistSessionState.pending(cleanedUrl, headers)
            app.playlistSessions[session.id] = session
            _uiState.update {
                it.copy(
                    isFetching = false,
                    retryStatus = null,
                    invalidUrlError = false,
                    routeError = null,
                    openPlaylistSessionId = session.id,
                )
            }
            return
        }

        _uiState.update {
            it.copy(
                isFetching = true,
                retryStatus = null,
                invalidUrlError = false,
                routeError = null,
            )
        }

        viewModelScope.launch {
            AnalyticsTracker.logFetchAttempt(origin = "home", url = cleanedUrl)
            var successFetchId: String? = null
            try {
                val appSettings = runCatching { settingsRepository.settingsFlow.first() }.getOrNull()
                val multiAudio = appSettings?.multiAudioTrackEnabled ?: false
                val sbEnabled = appSettings?.sponsorBlockEnabled ?: false
                when (val result = router.fetch(
                    url = cleanedUrl,
                    headers = headers,
                    forceDirect = forceDirect,
                    maxRetries = 2,
                    multiAudioEnabled = multiAudio,
                    sponsorBlockEnabled = sbEnabled,
                    onRetry = { attempt, max ->
                        _uiState.update { it.copy(retryStatus = attempt to max) }
                    }
                )) {
                    is RouteResult.PlaylistDetected -> {
                        AnalyticsTracker.logFetchResult("home", cleanedUrl, "playlist")
                        val session = PlaylistSessionState.pending(result.url, headers)
                        app.playlistSessions[session.id] = session
                        _uiState.update {
                            it.copy(
                                isFetching = false,
                                retryStatus = null,
                                openPlaylistSessionId = session.id,
                            )
                        }
                    }
                    is RouteResult.Fetched -> {
                        AnalyticsTracker.logFetchResult(
                            "home",
                            cleanedUrl,
                            "success",
                            result.result.reportedStreamCount,
                        )
                        val id = UUID.randomUUID().toString()
                        fetchResultCache[id] = FetchHandoff(result = result.result)
                        _uiState.update { it.copy(isFetching = false, retryStatus = null) }
                        successFetchId = id
                    }
                    else -> {
                        AnalyticsTracker.logFetchResult("home", cleanedUrl, result::class.simpleName ?: "error")
                        _uiState.update {
                            it.copy(isFetching = false, retryStatus = null, routeError = result)
                        }
                    }
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Throwable) {
                AnalyticsTracker.logFetchResult("home", cleanedUrl, "throwable")
                _uiState.update {
                    it.copy(
                        isFetching = false,
                        retryStatus = null,
                        routeError = RouteResult.ExtractorError(e.message ?: "An unexpected error occurred")
                    )
                }
            }

            successFetchId?.let { id ->
                runCatching { onSuccess(id) }
            }
        }
    }

    fun consumeOpenPlaylistSession() = _uiState.update { it.copy(openPlaylistSessionId = null) }

    private fun cleanVideoUrl(url: String): String {
        try {
            val uri = Uri.parse(url)
            val host = uri.host?.lowercase() ?: return url
            if (host.contains("youtube.com") || host.contains("youtu.be")) {
                if (host.contains("youtu.be")) {
                    val path = uri.path ?: return url
                    return "https://youtu.be$path"
                }
                val videoId = uri.getQueryParameter("v")
                if (videoId != null) {
                    return "https://www.youtube.com/watch?v=$videoId"
                }
                val path = uri.path ?: return url
                if (path.startsWith("/shorts/") || path.startsWith("/embed/")) {
                    return "https://www.youtube.com$path"
                }
            }
        } catch (_: Exception) {}
        return url
    }
}

private fun MutableStateFlow<HomeUiState>.update(block: (HomeUiState) -> HomeUiState) {
    value = block(value)
}
